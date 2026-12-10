package com.vpnshare.client

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // If the proxy service was killed while its global setting survived, don't strand the watch offline.
        WearSystemProxy.clearStale(this)
    }
}
