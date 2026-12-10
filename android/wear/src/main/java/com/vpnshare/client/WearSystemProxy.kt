package com.vpnshare.client

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log

/** Management for Wear OS's legacy global HTTP proxy setting. */
object WearSystemProxy {
    const val HOST = "127.0.0.1"
    const val PORT = 10808
    const val ENDPOINT = "$HOST:$PORT"
    private const val DISABLED = ":0"

    fun hasWritePermission(context: Context): Boolean =
        context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun enable(context: Context) {
        if (!hasWritePermission(context)) throw SecurityException("WRITE_SECURE_SETTINGS is not granted")
        val resolver = context.contentResolver
        val current = Settings.Global.getString(resolver, Settings.Global.HTTP_PROXY).orEmpty()
        if (current.isNotBlank() && current != DISABLED && current != ENDPOINT) {
            throw IllegalStateException("Another system proxy is already configured")
        }
        if (!Settings.Global.putString(resolver, Settings.Global.HTTP_PROXY, ENDPOINT)) {
            throw IllegalStateException("System rejected the HTTP proxy setting")
        }
        val actual = Settings.Global.getString(resolver, Settings.Global.HTTP_PROXY)
        if (actual != ENDPOINT) throw IllegalStateException("System proxy setting did not take effect")
    }

    fun disableIfOurs(context: Context) {
        if (!hasWritePermission(context)) return
        val resolver = context.contentResolver
        if (Settings.Global.getString(resolver, Settings.Global.HTTP_PROXY) == ENDPOINT) {
            // :0 tells system_server to drop its cached ProxyInfo as well as the setting.
            Settings.Global.putString(resolver, Settings.Global.HTTP_PROXY, DISABLED)
        }
    }

    fun clearStale(context: Context) {
        try { disableIfOurs(context) }
        catch (t: Throwable) { Log.w("vpnclient", "Could not clear stale system proxy", t) }
    }
}
