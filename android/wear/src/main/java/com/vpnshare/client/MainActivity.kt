package com.vpnshare.client

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity() {
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1000)
        }
    }

    private lateinit var home: View
    private lateinit var settings: View
    private lateinit var powerButton: MaterialButton
    private lateinit var status: TextView
    private lateinit var error: TextView
    private lateinit var download: TextView
    private lateinit var upload: TextView
    private lateinit var host: TextInputEditText
    private lateinit var port: TextInputEditText
    private lateinit var username: TextInputEditText
    private lateinit var password: TextInputEditText

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (it.resultCode == RESULT_OK) startVpnService(ProxyVpnService.ACTION_START)
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_wear)
        home = findViewById(R.id.page_home)
        settings = findViewById(R.id.page_settings)
        powerButton = findViewById(R.id.btn_power)
        status = findViewById(R.id.tv_status)
        error = findViewById(R.id.tv_error)
        download = findViewById(R.id.tv_download)
        upload = findViewById(R.id.tv_upload)
        host = findViewById(R.id.et_host)
        port = findViewById(R.id.et_port)
        username = findViewById(R.id.et_user)
        password = findViewById(R.id.et_pass)

        val config = Prefs.load(this)
        host.setText(config.host)
        port.setText(config.port.toString())
        username.setText(config.user)
        password.setText(config.pass)
        powerButton.setOnClickListener { toggleVpn() }
        findViewById<MaterialButton>(R.id.btn_settings).setOnClickListener { showSettings(true) }
        findViewById<MaterialButton>(R.id.btn_back).setOnClickListener { showSettings(false) }
        findViewById<MaterialButton>(R.id.btn_apply).setOnClickListener { saveSettings() }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onResume() {
        super.onResume()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    override fun onPause() {
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    @Deprecated("Back handling kept compatible with Wear OS API 30")
    override fun onBackPressed() {
        if (settings.visibility == View.VISIBLE) showSettings(false) else super.onBackPressed()
    }

    private fun showSettings(show: Boolean) {
        settings.visibility = if (show) View.VISIBLE else View.GONE
        home.visibility = if (show) View.GONE else View.VISIBLE
    }

    private fun toggleVpn() {
        try {
            if (VpnState.running) {
                startVpnService(ProxyVpnService.ACTION_STOP)
                return
            }
            if (!Prefs.load(this).valid()) {
                Toast.makeText(this, "ابتدا سرور را تنظیم کنید", Toast.LENGTH_LONG).show()
                showSettings(true)
                return
            }
            val permissionIntent = VpnService.prepare(this)
            if (permissionIntent != null) vpnPermission.launch(permissionIntent)
            else startVpnService(ProxyVpnService.ACTION_START)
        } catch (t: Throwable) {
            reportStartError(t)
        }
    }

    private fun startVpnService(action: String) {
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, ProxyVpnService::class.java).setAction(action)
            )
        } catch (t: Throwable) {
            reportStartError(t)
        }
    }

    private fun reportStartError(t: Throwable) {
        Log.e("vpnclient", "Unable to request VPN start", t)
        val chain = generateSequence(t) { it.cause }.toList()
        val detail = chain.mapNotNull { it.message }.joinToString(" ")
        val vpnApiUnavailable = detail.contains("IConnectivityManager") ||
            detail.contains("prepareVpn") || detail.contains("Attempt to invoke interface method")
        VpnState.error = if (vpnApiUnavailable) {
            "سرویس VPN سیستم روی این ساعت در دسترس نیست؛ اتصال سراسری روی این نسخهٔ Wear OS ممکن نیست."
        } else {
            "اتصال شروع نشد: ${t.message ?: t.javaClass.simpleName}"
        }
        render()
        Toast.makeText(this, VpnState.error, Toast.LENGTH_LONG).show()
    }

    private fun saveSettings() {
        val serverHost = host.text?.toString()?.trim().orEmpty()
        val serverPort = port.text?.toString()?.trim()?.toIntOrNull() ?: -1
        if (serverHost.isEmpty() || serverPort !in 1..65535) {
            Toast.makeText(this, "آدرس یا پورت نامعتبر است", Toast.LENGTH_LONG).show()
            return
        }
        Prefs.save(
            this,
            Prefs.Cfg(serverHost, serverPort, username.text?.toString().orEmpty(), password.text?.toString().orEmpty())
        )
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(host.windowToken, 0)
        Toast.makeText(
            this,
            if (VpnState.running) "ذخیره شد؛ برای اعمال قطع و وصل کنید" else "تنظیمات ذخیره شد",
            Toast.LENGTH_LONG
        ).show()
        showSettings(false)
    }

    private fun render() {
        val connected = VpnState.running
        status.text = if (connected) "متصل" else "قطع"
        status.setTextColor(if (connected) Color.rgb(83, 205, 135) else Color.WHITE)
        powerButton.text = if (connected) "قطع VPN" else "اتصال"
        powerButton.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (connected) Color.rgb(175, 52, 52) else Color.rgb(49, 115, 230)
        )
        val problem = VpnState.error
        error.visibility = if (!connected && problem != null) View.VISIBLE else View.GONE
        error.text = problem.orEmpty()
        download.text = "↓ ${Fmt.speed(VpnState.downSpeed)}"
        upload.text = "↑ ${Fmt.speed(VpnState.upSpeed)}"
        download.visibility = if (connected) View.VISIBLE else View.GONE
        upload.visibility = if (connected) View.VISIBLE else View.GONE
    }
}
