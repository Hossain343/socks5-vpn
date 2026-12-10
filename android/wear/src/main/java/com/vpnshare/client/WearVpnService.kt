package com.vpnshare.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

/** Full-device TUN VPN: IPv4/IPv6 routes enter the shared Rust engine; this app UID is excluded to avoid a proxy loop. */
class WearVpnService : VpnService() {
    companion object {
        const val ACTION_START = "com.vpnshare.client.wear.VPN_START"
        const val ACTION_STOP = "com.vpnshare.client.wear.VPN_STOP"
        private const val CHANNEL = "wear-vpn"
        private const val NOTIFICATION_ID = 41
        private const val TAG = "vpnclient"
        private const val TUN_ADDR = "10.8.0.2"
        private const val TUN_DNS = "10.8.0.1"
        private const val TUN_V6 = "fd00:8::2"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastUp = 0L
    private var lastDown = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (!VpnState.running) return
            try {
                val stats = Native.stats()
                if (stats.size < 5 || stats[0] == 0L) {
                    val error = Native.lastError()
                    fail(error.ifBlank { "اتصال تونل قطع شد" })
                    return
                }
                VpnState.upSpeed = (stats[1] - lastUp).coerceAtLeast(0)
                VpnState.downSpeed = (stats[2] - lastDown).coerceAtLeast(0)
                VpnState.totalUp = stats[1]
                VpnState.totalDown = stats[2]
                VpnState.sessions = stats[3]
                lastUp = stats[1]
                lastDown = stats[2]
                notifyState("↓ ${Fmt.speed(VpnState.downSpeed)}  ↑ ${Fmt.speed(VpnState.upSpeed)}")
                handler.postDelayed(this, 1000)
            } catch (t: Throwable) {
                fail("خواندن وضعیت تونل ناموفق بود: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat("در حال آماده‌سازی تونل VPN…")
        when (intent?.action) {
            ACTION_STOP -> stopVpn()
            else -> startVpn()
        }
        return START_NOT_STICKY
    }

    private fun startVpn() {
        if (VpnState.running) return
        VpnState.error = null
        VpnState.resetStats()
        val cfg = Prefs.load(this)
        if (!cfg.valid()) {
            fail("ابتدا آدرس و پورت سرور SOCKS5 را تنظیم کنید")
            return
        }
        try {
            if (VpnService.prepare(this) != null) {
                fail("مجوز VPN سیستم داده نشده است؛ اتصال را از داخل برنامه دوباره شروع کنید.")
                return
            }
            verifySocks5Upstream(cfg)

            val builder = Builder()
                .setSession("VPN Share · SOCKS5")
                .setMtu(1500)
                .addAddress(TUN_ADDR, 32)
                .addAddress(TUN_V6, 128)
                .addDnsServer(TUN_DNS)
                // Route both IP families into the TUN: the Rust engine carries TCP and UDP
                // through SOCKS5 CONNECT and UDP ASSOCIATE. DNS is answered by its fake-DNS layer.
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
            try {
                // The app's own SOCKS control/relay sockets must use the physical network,
                // not re-enter this VPN and loop forever.
                builder.addDisallowedApplication(packageName)
            } catch (t: Exception) {
                throw IllegalStateException("Could not exclude the VPN's own upstream sockets", t)
            }
            if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)

            val tun = builder.establish() ?: throw IllegalStateException("Android did not create the VPN TUN interface")
            val fd = tun.detachFd()
            val started = try {
                Native.start(fd, cfg.host.trim(), cfg.port, cfg.user, cfg.pass)
            } catch (t: Throwable) {
                try { ParcelFileDescriptor.adoptFd(fd).close() } catch (_: Exception) {}
                throw t
            }
            if (!started) {
                try { ParcelFileDescriptor.adoptFd(fd).close() } catch (_: Exception) {}
                throw IllegalStateException(Native.lastError().ifBlank { "Native VPN engine failed to start" })
            }

            lastUp = 0
            lastDown = 0
            VpnState.running = true
            notifyState("تونل کامل VPN روی SOCKS5 فعال است")
            handler.removeCallbacks(ticker)
            handler.postDelayed(ticker, 1000)
        } catch (t: Throwable) {
            Log.e(TAG, "Wear VPN startup failed", t)
            fail(explain(t))
        }
    }

    /** Check server reachability, configured auth, and UDP ASSOCIATE before changing device routes. */
    private fun verifySocks5Upstream(cfg: Prefs.Cfg) {
        val user = cfg.user.toByteArray(StandardCharsets.UTF_8)
        val pass = cfg.pass.toByteArray(StandardCharsets.UTF_8)
        val auth = cfg.user.isNotEmpty()
        if (auth && (user.size !in 1..255 || pass.size > 255)) {
            throw IOException("SOCKS5 username/password must fit the RFC 1929 1–255 byte limit")
        }
        Socket().use { socket ->
            if (!protect(socket)) throw IOException("Android could not protect the SOCKS5 preflight socket")
            socket.connect(InetSocketAddress(cfg.host.trim(), cfg.port), 12_000)
            socket.soTimeout = 12_000
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            output.write(if (auth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
            output.flush()
            val version = input.readUnsignedByte()
            val method = input.readUnsignedByte()
            if (version != 5) throw IOException("Upstream is not a SOCKS5 server")
            when (method) {
                0 -> Unit
                2 -> {
                    if (!auth) throw IOException("SOCKS5 server requires credentials")
                    output.writeByte(1)
                    output.writeByte(user.size)
                    output.write(user)
                    output.writeByte(pass.size)
                    output.write(pass)
                    output.flush()
                    if (input.readUnsignedByte() != 1 || input.readUnsignedByte() != 0) {
                        throw IOException("SOCKS5 username/password authentication failed")
                    }
                }
                0xff -> throw IOException("SOCKS5 server rejected all authentication methods")
                else -> throw IOException("SOCKS5 server selected an unsupported authentication method")
            }

            // A full-device tunnel includes UDP: fail before installing routes if the server
            // cannot create the RFC 1928 UDP relay required by the Rust engine.
            output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            val reply = ByteArray(4)
            input.readFully(reply)
            if (reply[0].toInt() != 5 || reply[1].toInt() != 0) {
                throw IOException("SOCKS5 UDP ASSOCIATE rejected (${reply[1].toInt() and 0xff})")
            }
            when (reply[3].toInt() and 0xff) {
                1 -> input.readFully(ByteArray(4))
                4 -> input.readFully(ByteArray(16))
                3 -> {
                    val length = input.readUnsignedByte()
                    input.readFully(ByteArray(length))
                }
                else -> throw IOException("SOCKS5 returned an invalid UDP relay address")
            }
            val relayPort = input.readUnsignedShort()
            if (relayPort == 0) throw IOException("SOCKS5 returned an invalid UDP relay port")
        }
    }

    private fun explain(t: Throwable): String {
        val detail = t.message.orEmpty()
        return when {
            t is SecurityException || detail.contains("permission", ignoreCase = true) ->
                "سیستم مجوز VpnService را نپذیرفت: ${detail.ifBlank { t.javaClass.simpleName }}"
            detail.contains("VPN", ignoreCase = true) || detail.contains("TUN", ignoreCase = true) ->
                "این firmware ساعت نتوانست رابط VPN/TUN بسازد: ${detail.ifBlank { t.javaClass.simpleName }}"
            else -> "راه‌اندازی VPN ناموفق بود: ${detail.ifBlank { t.javaClass.simpleName }}"
        }
    }

    private fun fail(message: String) {
        VpnState.error = message
        stopVpn()
    }

    private fun stopVpn() {
        handler.removeCallbacks(ticker)
        try { Native.stop() } catch (t: Throwable) { Log.w(TAG, "Native VPN stop failed", t) }
        VpnState.running = false
        VpnState.upSpeed = 0
        VpnState.downSpeed = 0
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onRevoke() {
        stopVpn()
        super.onRevoke()
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        try { Native.stop() } catch (t: Throwable) { Log.w(TAG, "Native VPN stop failed", t) }
        VpnState.running = false
        super.onDestroy()
    }

    private fun notifyState(text: String) {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text, true))
    }

    private fun startForegroundCompat(text: String) {
        val notification = buildNotification(text, false)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String, active: Boolean): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Wear full VPN", NotificationManager.IMPORTANCE_LOW))
        }
        val pending = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_power)
            .setContentTitle(if (active) "VPN کامل متصل است" else "VPN Share")
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(active)
            .build()
    }
}
