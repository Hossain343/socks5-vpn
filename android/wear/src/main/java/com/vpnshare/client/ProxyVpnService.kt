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
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.Log

class ProxyVpnService : VpnService() {
    companion object {
        const val ACTION_START = "com.vpnshare.client.START"
        const val ACTION_STOP = "com.vpnshare.client.STOP"
        private const val CHANNEL = "vpn"
        private const val NOTIFICATION_ID = 1
        private const val TUN_ADDR = "10.8.0.2"
        private const val TUN_DNS = "10.8.0.1"
        private const val TAG = "vpnclient"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastUp = 0L
    private var lastDown = 0L

    private val tick = object : Runnable {
        override fun run() {
            if (!VpnState.running) return
            try {
                val stats = Native.stats()
                if (stats.size < 5 || stats[0] == 0L) {
                    fail(nativeError().ifEmpty { "اتصال قطع شد" })
                    return
                }
                VpnState.upSpeed = stats[1] - lastUp
                VpnState.downSpeed = stats[2] - lastDown
                lastUp = stats[1]
                lastDown = stats[2]
                VpnState.totalUp = stats[1]
                VpnState.totalDown = stats[2]
                VpnState.sessions = stats[3]
                notifyState()
                handler.postDelayed(this, 1000)
            } catch (t: Throwable) {
                Log.e(TAG, "VPN stats failed", t)
                fail("خطا در هسته VPN: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            // Android requires foreground promotion before doing VPN startup work.
            goForeground("در حال آماده‌سازی…")
            when (intent?.action) {
                ACTION_STOP -> stopVpn()
                else -> startVpn()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "VPN service startup failed", t)
            VpnState.error = "شروع سرویس ناموفق بود: ${t.message ?: t.javaClass.simpleName}"
            stopNativeSafely()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startVpn() {
        if (VpnState.running) return
        VpnState.error = null
        VpnState.resetStats()
        val cfg = Prefs.load(this)
        if (!cfg.valid()) {
            fail("ابتدا سرور را تنظیم کنید")
            openApp()
            return
        }
        if (VpnService.prepare(this) != null) {
            fail("مجوز VPN داده نشده است")
            openApp()
            return
        }

        var detachedFd: Int? = null
        try {
            val builder = Builder()
                .setSession("VPN Share")
                .setMtu(1500)
                .addAddress(TUN_ADDR, 24)
                .addDnsServer(TUN_DNS)
            try { builder.addDisallowedApplication(packageName) } catch (_: Exception) {}
            for ((ip, prefix) in Routes.compute()) builder.addRoute(ip, prefix)
            builder.addRoute(TUN_DNS, 32)
            if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)

            val pfd: ParcelFileDescriptor = builder.establish()
                ?: throw IllegalStateException("سیستم تونل VPN را نساخت")
            val fd = pfd.detachFd()
            detachedFd = fd

            if (!Native.start(fd, cfg.host.trim(), cfg.port, cfg.user, cfg.pass)) {
                val reason = nativeError().ifEmpty { "شروع هسته ناموفق بود" }
                closeDetachedFd(detachedFd)
                detachedFd = null
                fail(reason)
                return
            }
            // Native owns and closes the TUN fd after a successful start.
            detachedFd = null
            lastUp = 0
            lastDown = 0
            VpnState.running = true
            notifyState()
            handler.postDelayed(tick, 1000)
        } catch (t: Throwable) {
            Log.e(TAG, "VPN tunnel setup failed", t)
            closeDetachedFd(detachedFd)
            VpnState.error = "راه‌اندازی تونل ناموفق بود: ${t.message ?: t.javaClass.simpleName}"
            stopNativeSafely()
            VpnState.running = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun nativeError(): String = try {
        Native.lastError()
    } catch (t: Throwable) {
        Log.e(TAG, "Unable to read native error", t)
        ""
    }

    private fun closeDetachedFd(fd: Int?) {
        if (fd == null) return
        try { ParcelFileDescriptor.adoptFd(fd).close() }
        catch (t: Throwable) { Log.w(TAG, "Could not close TUN descriptor", t) }
    }

    private fun stopNativeSafely() {
        try { Native.stop() }
        catch (t: Throwable) { Log.e(TAG, "Native VPN stop failed", t) }
    }

    private fun fail(message: String) {
        VpnState.error = message
        stopVpn()
    }

    private fun stopVpn() {
        handler.removeCallbacks(tick)
        stopNativeSafely()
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
        handler.removeCallbacks(tick)
        stopNativeSafely()
        VpnState.running = false
        super.onDestroy()
    }

    private fun openApp() {
        try {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to reopen watch UI", t)
        }
    }

    private fun notifyState() {
        val speed = "↓ ${Fmt.speed(VpnState.downSpeed)}  ↑ ${Fmt.speed(VpnState.upSpeed)}"
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(speed))
    }

    private fun goForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "VPN", NotificationManager.IMPORTANCE_LOW))
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_power)
            .setContentTitle(if (VpnState.running) "VPN متصل است" else "VPN Share")
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setOngoing(VpnState.running)
            .build()
    }
}
