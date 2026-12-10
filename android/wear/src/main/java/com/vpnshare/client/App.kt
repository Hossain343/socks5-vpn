package com.vpnshare.client

import android.app.Application

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // A process restart is not proof that the VPN engine is alive. Reset UI state;
        // Android owns tunnel teardown/authorization and may restore the always-on service itself.
        VpnState.running = false
    }
}
