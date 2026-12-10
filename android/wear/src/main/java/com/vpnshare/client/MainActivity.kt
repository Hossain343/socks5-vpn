package com.vpnshare.client

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Toast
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
    private lateinit var host: TextInputEditText
    private lateinit var port: TextInputEditText
    private lateinit var username: TextInputEditText
    private lateinit var password: TextInputEditText

    private val vpnPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            startVpnService(WearVpnService.ACTION_START)
        } else {
            VpnState.error = "مجوز VPN در پنجرهٔ سیستم تأیید نشد"
            render()
        }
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
        if (VpnState.running) {
            startVpnService(WearVpnService.ACTION_STOP)
            return
        }
        if (!Prefs.load(this).valid()) {
            VpnState.error = "ابتدا سرور SOCKS5 را تنظیم کنید"
            showSettings(true)
            render()
            return
        }
        try {
            val consentIntent = VpnService.prepare(this)
            if (consentIntent != null) vpnPermission.launch(consentIntent)
            else startVpnService(WearVpnService.ACTION_START)
        } catch (t: Throwable) {
            Log.e("vpnclient", "Wear OS VPN service is unavailable", t)
            VpnState.error = "سرویس VPN این نسخهٔ Wear OS در دسترس نیست: ${t.message ?: t.javaClass.simpleName}"
            render()
            Toast.makeText(this, VpnState.error, Toast.LENGTH_LONG).show()
        }
    }

    private fun startVpnService(action: String) {
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, WearVpnService::class.java).setAction(action)
            )
        } catch (t: Throwable) {
            Log.e("vpnclient", "Unable to start Wear VPN service", t)
            VpnState.error = "شروع سرویس VPN ناموفق بود: ${t.message ?: t.javaClass.simpleName}"
            render()
            Toast.makeText(this, VpnState.error, Toast.LENGTH_LONG).show()
        }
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
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(host.windowToken, 0)
        Toast.makeText(
            this,
            if (VpnState.running) "ذخیره شد؛ برای اعمال تنظیمات VPN را خاموش و روشن کنید" else "تنظیمات ذخیره شد",
            Toast.LENGTH_LONG
        ).show()
        showSettings(false)
    }

    private fun render() {
        val active = VpnState.running
        status.text = if (active) "VPN روشن" else "VPN خاموش"
        status.setTextColor(if (active) Color.rgb(83, 205, 135) else Color.WHITE)
        powerButton.text = if (active) "خاموش کردن VPN" else "شروع VPN کامل"
        powerButton.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (active) Color.rgb(175, 52, 52) else Color.rgb(49, 115, 230)
        )
        val problem = VpnState.error
        error.visibility = if (!active && problem != null) View.VISIBLE else View.GONE
        error.text = problem.orEmpty()
        findViewById<View>(R.id.tv_proxy_limits).visibility = if (active) View.VISIBLE else View.GONE
    }
}
