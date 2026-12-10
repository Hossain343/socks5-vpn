package com.vpnshare.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

class ClearStaleProxyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        try {
            WearSystemProxy.clearStale(context.applicationContext)
        } catch (t: Throwable) {
            Log.w("vpnclient", "Unable to clear stale watch proxy after boot", t)
        }
    }
}
