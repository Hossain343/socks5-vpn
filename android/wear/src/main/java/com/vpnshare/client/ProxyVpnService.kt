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

class ProxyVpnService : VpnService() {
    companion object {
        const val ACTION_START = "com.vpnshare.client.START"
        const val ACTION_STOP = "com.vpnshare.client.STOP"
        private const val CHANNEL = "vpn"
        private const val NOTIFICATION_ID = 1
        private const val TUN_ADDR = "10.8.0.2"
        private const val TUN_DNS = "10.8.0.1"
    }

    private val handler = Handler(Looper.getMainLooper())
    private var lastUp = 0L
    private var lastDown = 0L

    private val tick = object : Runnable {
        override fun run() {
            if (!VpnState.running) return
            val stats = Native.stats()
            if (stats.size < 5 || stats[0] == 0L) {
                val error = Native.lastError()
                fail(error.ifEmpty { "اتصال قطع شد" })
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
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground("در حال آماده‌سازی…")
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
            fail("ابتدا سرور را تنظیم کنید")
            openApp()
            return
        }
        if (VpnService.prepare(this) != null) {
            fail("مجوز VPN داده نشده است")
            openApp()
            return
        }

        val builder = Builder()
            .setSession("VPN Share")
            .setMtu(1500)
            .addAddress(TUN_ADDR, 24)
            .addDnsServer(TUN_DNS)
        try { builder.addDisallowedApplication(packageName) } catch (_: Exception) {}
        for ((ip, prefix) in Routes.compute()) builder.addRoute(ip, prefix)
        builder.addRoute(TUN_DNS, 32)
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)

        val pfd: ParcelFileDescriptor? = try { builder.establish() } catch (_: Exception) { null }
        if (pfd == null) {
            fail("ساخت VPN ناموفق بود")
            return
        }
        val fd = pfd.detachFd()
        if (!Native.start(fd, cfg.host.trim(), cfg.port, cfg.user, cfg.pass)) {
            try { ParcelFileDescriptor.adoptFd(fd).close() } catch (_: Exception) {}
            fail(Native.lastError().ifEmpty { "شروع هسته ناموفق بود" })
            return
        }
        lastUp = 0
        lastDown = 0
        VpnState.running = true
        notifyState()
        handler.postDelayed(tick, 1000)
    }

    private fun fail(message: String) {
        VpnState.error = message
        stopVpn()
    }

    private fun stopVpn() {
        handler.removeCallbacks(tick)
        Native.stop()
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
        Native.stop()
        VpnState.running = false
        super.onDestroy()
    }

    private fun openApp() {
        try {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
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
