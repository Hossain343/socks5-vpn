package com.vpnshare.client

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/** Local HTTP proxy frontend; each request is carried through the saved remote SOCKS5 server. */
class WatchProxyService : Service() {
    companion object {
        const val ACTION_START = "com.vpnshare.client.PROXY_START"
        const val ACTION_STOP = "com.vpnshare.client.PROXY_STOP"
        private const val CHANNEL = "watch-proxy"
        private const val NOTIFICATION_ID = 31
        private const val TAG = "vpnclient"
    }

    @Volatile private var proxy: LocalSocksHttpProxy? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForegroundCompat("در حال راه‌اندازی پراکسی…")
            when (intent?.action) {
                ACTION_STOP -> stopProxy()
                else -> startProxy()
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Wear proxy startup failed", t)
            VpnState.running = false
            VpnState.error = explain(t)
            stopProxy()
        }
        return START_NOT_STICKY
    }

    private fun startProxy() {
        if (VpnState.running) return
        VpnState.error = null
        VpnState.resetStats()
        val cfg = Prefs.load(this)
        if (!cfg.valid()) {
            VpnState.error = "ابتدا سرور SOCKS5 را تنظیم کنید"
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (!WearSystemProxy.hasWritePermission(this)) {
            VpnState.error = "یک‌بار مجوز Secure Settings را با ADB بدهید؛ راهنما در تنظیمات برنامه است."
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        val local = LocalSocksHttpProxy(cfg)
        try {
            local.start()
            local.verifyUpstream()
            WearSystemProxy.enable(this)
            proxy = local
            VpnState.running = true
            notifyState("پراکسی HTTP → SOCKS5 فعال")
        } catch (t: Throwable) {
            local.close()
            WearSystemProxy.clearStale(this)
            throw t
        }
    }

    private fun explain(t: Throwable): String {
        val detail = t.message.orEmpty()
        return when {
            t is SecurityException || detail.contains("WRITE_SECURE_SETTINGS") ->
                "مجوز سیستمی تنظیم پراکسی داده نشده؛ دستور ADB را در تنظیمات اجرا کنید."
            detail.contains("Another system proxy") ->
                "پراکسی سیستمی دیگری تنظیم است؛ ابتدا آن را خاموش کنید."
            else -> "راه‌اندازی SOCKS5 ناموفق بود: ${detail.ifEmpty { t.javaClass.simpleName }}"
        }
    }

    private fun stopProxy() {
        proxy?.close()
        proxy = null
        WearSystemProxy.clearStale(this)
        VpnState.running = false
        VpnState.upSpeed = 0
        VpnState.downSpeed = 0
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        proxy?.close()
        proxy = null
        WearSystemProxy.clearStale(this)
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
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Watch SOCKS5 proxy", NotificationManager.IMPORTANCE_LOW))
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_power)
            .setContentTitle(if (active) "SOCKS5 فعال" else "VPN Share")
            .setContentText(text)
            .setContentIntent(pendingIntent)
            .setOngoing(active)
            .build()
    }
}
