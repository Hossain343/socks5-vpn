package com.vpnshare.client

import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Local HTTP proxy frontend that carries HTTP CONNECT/HTTP requests over the configured SOCKS5 server. */
class LocalSocksHttpProxy(
    private val config: Prefs.Cfg,
    private val listenPort: Int = 10808
) : AutoCloseable {
    companion object {
        private const val TAG = "vpnclient"
        private const val MAX_HEADER_BYTES = 32 * 1024
        private const val CONNECT_TIMEOUT_MS = 12_000
    }

    private val running = AtomicBoolean(false)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(
        2, 8, 30, TimeUnit.SECONDS, LinkedBlockingQueue(64),
        { r -> Thread(r, "wear-socks-http-proxy").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )
    @Volatile private var server: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null

    fun verifyUpstream() {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(config.host.trim(), config.port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = CONNECT_TIMEOUT_MS
            socks5Authenticate(socket)
        }
    }

    fun start() {
        check(running.compareAndSet(false, true)) { "Proxy is already running" }
        try {
            val listener = ServerSocket()
            listener.reuseAddress = true
            listener.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), listenPort), 16)
            server = listener
            acceptThread = Thread({ acceptLoop(listener) }, "wear-proxy-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "Local HTTP proxy listening on 127.0.0.1:$listenPort")
        } catch (t: Throwable) {
            running.set(false)
            close()
            throw t
        }
    }

    private fun acceptLoop(listener: ServerSocket) {
        while (running.get()) {
            try {
                val client = listener.accept()
                client.tcpNoDelay = true
                clients.add(client)
                workers.execute {
                    try { handle(client) }
                    catch (t: Throwable) {
                        if (running.get()) Log.w(TAG, "Local proxy request failed: ${t.message}")
                    } finally {
                        clients.remove(client)
                        try { client.close() } catch (_: Exception) {}
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) Log.e(TAG, "Local proxy accept failed", t)
                break
            }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = 20_000
        val input = client.getInputStream()
        val output = client.getOutputStream()
        val headerBytes = readHeader(input) ?: return
        val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
        val lines = headerText.split("\r\n")
        val request = lines.firstOrNull()?.split(Regex("\\s+")) ?: emptyList()
        if (request.size < 3) {
            respond(output, 400, "Bad Request")
            return
        }

        val method = request[0].uppercase()
        val target = request[1]
        val version = request[2].takeIf { it.startsWith("HTTP/") } ?: "HTTP/1.1"
        val connect = method == "CONNECT"
        val uri = try {
            if (connect) URI("http://$target") else URI(target)
        } catch (_: Exception) {
            null
        }
        val remoteHost = uri?.host?.trim('[', ']')?.takeIf { it.isNotBlank() }
        val remotePort = when {
            uri == null -> -1
            uri.port > 0 -> uri.port
            connect -> 443
            uri.scheme.equals("https", ignoreCase = true) -> 443
            else -> 80
        }
        if (remoteHost == null || remotePort !in 1..65535) {
            respond(output, 400, "Invalid proxy target")
            return
        }

        val upstream = Socket()
        var responseStarted = false
        clients.add(upstream)
        try {
            upstream.connect(InetSocketAddress(config.host.trim(), config.port), CONNECT_TIMEOUT_MS)
            upstream.soTimeout = CONNECT_TIMEOUT_MS
            socks5Connect(upstream, remoteHost, remotePort)
            upstream.soTimeout = 0
            val upstreamOut = upstream.getOutputStream()
            if (connect) {
                output.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: VPNShare-Wear\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                output.flush()
                responseStarted = true
            } else {
                val requestUri = requireNotNull(uri)
                val path = buildString {
                    append(requestUri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
                    requestUri.rawQuery?.let { append('?').append(it) }
                }
                upstreamOut.write("$method $path $version\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                for (line in lines.drop(1)) {
                    if (line.isEmpty()) continue
                    val name = line.substringBefore(':').trim()
                    if (name.equals("Proxy-Connection", true) || name.equals("Proxy-Authorization", true)) continue
                    upstreamOut.write(line.toByteArray(StandardCharsets.ISO_8859_1))
                    upstreamOut.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                }
                upstreamOut.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                upstreamOut.flush()
            }
            client.soTimeout = 0
            responseStarted = true
            bridge(input, output, upstream)
        } catch (t: Throwable) {
            Log.w(TAG, "SOCKS5 request to $remoteHost:$remotePort failed: ${t.message}")
            if (!responseStarted) try { respond(output, 502, "SOCKS5 upstream failed") } catch (_: Exception) {}
        } finally {
            clients.remove(upstream)
            try { upstream.close() } catch (_: Exception) {}
        }
    }

    private fun socks5Authenticate(socket: Socket) {
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val userBytes = config.user.toByteArray(StandardCharsets.UTF_8)
        val passBytes = config.pass.toByteArray(StandardCharsets.UTF_8)
        val useAuth = config.user.isNotEmpty() || config.pass.isNotEmpty()
        if (useAuth && (userBytes.isEmpty() || passBytes.isEmpty() || userBytes.size > 255 || passBytes.size > 255)) {
            throw IllegalArgumentException("SOCKS5 username and password must both be 1–255 UTF-8 bytes")
        }
        output.write(if (useAuth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
        output.flush()
        val version = input.read()
        val authMethod = input.read()
        if (version != 5 || authMethod == 0xff) throw IOExceptionLike("SOCKS5 server rejected authentication methods")
        when (authMethod) {
            0 -> Unit
            2 -> {
                if (!useAuth) throw IOExceptionLike("SOCKS5 server requires a username and password")
                output.write(byteArrayOf(1, userBytes.size.toByte()))
                output.write(userBytes)
                output.write(passBytes.size)
                output.write(passBytes)
                output.flush()
                if (input.read() != 1 || input.read() != 0) throw IOExceptionLike("SOCKS5 authentication failed")
            }
            else -> throw IOExceptionLike("SOCKS5 server selected an unsupported authentication method")
        }
    }

    private fun socks5Connect(socket: Socket, host: String, port: Int) {
        socks5Authenticate(socket)
        val input = socket.getInputStream()
        val output = socket.getOutputStream()
        val address = numericAddress(host)
        when {
            address is java.net.Inet4Address -> {
                output.write(byteArrayOf(5, 1, 0, 1))
                output.write(address.address)
            }
            address is java.net.Inet6Address -> {
                output.write(byteArrayOf(5, 1, 0, 4))
                output.write(address.address)
            }
            else -> {
                val domain = host.toByteArray(StandardCharsets.UTF_8)
                if (domain.isEmpty() || domain.size > 255) throw IllegalArgumentException("Invalid SOCKS5 destination hostname")
                output.write(byteArrayOf(5, 1, 0, 3, domain.size.toByte()))
                output.write(domain)
            }
        }
        output.write((port shr 8) and 0xff)
        output.write(port and 0xff)
        output.flush()

        val response = ByteArray(4)
        readFully(input, response)
        if (response[0].toInt() != 5) throw IOExceptionLike("Invalid SOCKS5 response")
        if (response[1].toInt() != 0) throw IOExceptionLike("SOCKS5 CONNECT rejected (${response[1].toInt() and 0xff})")
        when (response[3].toInt() and 0xff) {
            1 -> skipFully(input, 4 + 2)
            4 -> skipFully(input, 16 + 2)
            3 -> {
                val length = input.read()
                if (length < 0) throw EOFException("Incomplete SOCKS5 domain response")
                skipFully(input, length + 2)
            }
            else -> throw IOExceptionLike("Invalid SOCKS5 address type")
        }
    }

    /** Only parse literal addresses locally; pass DNS names to SOCKS5 to avoid local DNS leaks. */
    private fun numericAddress(host: String): InetAddress? {
        if (host.contains(':')) return try { InetAddress.getByName(host) } catch (_: Exception) { null }
        val octets = host.split('.')
        if (octets.size != 4 || octets.any { it.isEmpty() || it.length > 3 || it.any { c -> !c.isDigit() } }) return null
        val numbers = octets.map { it.toIntOrNull() ?: return null }
        if (numbers.any { it !in 0..255 }) return null
        return try { InetAddress.getByAddress(numbers.map { it.toByte() }.toByteArray()) }
        catch (_: Exception) { null }
    }

    private fun bridge(clientInput: InputStream, clientOutput: OutputStream, upstream: Socket) {
        val upstreamInput = upstream.getInputStream()
        val upstreamOutput = upstream.getOutputStream()
        val clientToServer = Thread({
            try {
                clientInput.copyTo(upstreamOutput)
                try { upstream.shutdownOutput() } catch (_: Exception) {}
            } catch (_: Exception) { }
        }, "wear-proxy-upload").apply { isDaemon = true; start() }
        try {
            upstreamInput.copyTo(clientOutput)
            clientOutput.flush()
        } finally {
            try { upstream.shutdownOutput() } catch (_: Exception) {}
            clientToServer.join(500)
        }
    }

    private fun readHeader(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        var matched = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val byte = input.read()
            if (byte < 0) return if (out.size() == 0) null else throw EOFException("Incomplete HTTP proxy header")
            out.write(byte)
            matched = when {
                matched == 0 && byte == '\r'.code -> 1
                matched == 1 && byte == '\n'.code -> 2
                matched == 2 && byte == '\r'.code -> 3
                matched == 3 && byte == '\n'.code -> 4
                byte == '\r'.code -> 1
                else -> 0
            }
            if (matched == 4) return out.toByteArray()
        }
        throw IllegalArgumentException("HTTP proxy headers exceed $MAX_HEADER_BYTES bytes")
    }

    private fun respond(output: OutputStream, status: Int, reason: String) {
        val body = "$status $reason\n".toByteArray(StandardCharsets.UTF_8)
        output.write("HTTP/1.1 $status $reason\r\nConnection: close\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        output.write(body)
        output.flush()
    }

    private fun readFully(input: InputStream, bytes: ByteArray) {
        var offset = 0
        while (offset < bytes.size) {
            val count = input.read(bytes, offset, bytes.size - offset)
            if (count < 0) throw EOFException("Incomplete SOCKS5 reply")
            offset += count
        }
    }

    private fun skipFully(input: InputStream, count: Int) {
        var remaining = count
        while (remaining > 0) {
            val skipped = input.skip(remaining.toLong()).toInt()
            if (skipped > 0) remaining -= skipped
            else {
                if (input.read() < 0) throw EOFException("Incomplete SOCKS5 address")
                remaining--
            }
        }
    }

    override fun close() {
        running.set(false)
        try { server?.close() } catch (_: Exception) {}
        server = null
        for (socket in clients) try { socket.close() } catch (_: Exception) {}
        clients.clear()
        workers.shutdownNow()
    }

    private class IOExceptionLike(message: String) : java.io.IOException(message)
}
