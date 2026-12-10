package com.vpnshare.client

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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
    companion object {
        private const val ADB_GRANT = "adb shell pm grant com.vpnshare.client.wear android.permission.WRITE_SECURE_SETTINGS"
    }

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
        powerButton.setOnClickListener { toggleProxy() }
        findViewById<MaterialButton>(R.id.btn_settings).setOnClickListener { showSettings(true) }
        findViewById<MaterialButton>(R.id.btn_back).setOnClickListener { showSettings(false) }
        findViewById<MaterialButton>(R.id.btn_apply).setOnClickListener { saveSettings() }
        findViewById<MaterialButton>(R.id.btn_copy_adb).setOnClickListener { copyAdbCommand() }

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

    private fun toggleProxy() {
        try {
            if (VpnState.running) {
                startProxyService(WatchProxyService.ACTION_STOP)
                return
            }
            if (!Prefs.load(this).valid()) {
                VpnState.error = "ابتدا سرور SOCKS5 را تنظیم کنید"
                showSettings(true)
                render()
                return
            }
            if (!WearSystemProxy.hasWritePermission(this)) {
                VpnState.error = "مجوز یک‌بارهٔ ADB لازم است؛ دستور را در تنظیمات ببینید."
                showSettings(true)
                render()
                Toast.makeText(this, VpnState.error, Toast.LENGTH_LONG).show()
                return
            }
            startProxyService(WatchProxyService.ACTION_START)
        } catch (t: Throwable) {
            reportStartError(t)
        }
    }

    private fun startProxyService(action: String) {
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, WatchProxyService::class.java).setAction(action)
            )
        } catch (t: Throwable) {
            reportStartError(t)
        }
    }

    private fun reportStartError(t: Throwable) {
        Log.e("vpnclient", "Unable to request Wear proxy", t)
        VpnState.error = when {
            t is SecurityException -> "مجوز Secure Settings یا اجرای سرویس داده نشده است. راهنمای تنظیمات را ببینید."
            else -> "شروع پراکسی ناموفق بود: ${t.message ?: t.javaClass.simpleName}"
        }
        render()
        Toast.makeText(this, VpnState.error, Toast.LENGTH_LONG).show()
    }

    private fun copyAdbCommand() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Wear proxy permission", ADB_GRANT))
        Toast.makeText(this, "دستور ADB کپی شد", Toast.LENGTH_LONG).show()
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
            if (VpnState.running) "ذخیره شد؛ برای اعمال پراکسی را خاموش و روشن کنید" else "تنظیمات ذخیره شد",
            Toast.LENGTH_LONG
        ).show()
        showSettings(false)
    }

    private fun render() {
        val active = VpnState.running
        status.text = if (active) "پراکسی روشن" else "پراکسی خاموش"
        status.setTextColor(if (active) Color.rgb(83, 205, 135) else Color.WHITE)
        powerButton.text = if (active) "خاموش کردن" else "شروع پراکسی"
        powerButton.backgroundTintList = android.content.res.ColorStateList.valueOf(
            if (active) Color.rgb(175, 52, 52) else Color.rgb(49, 115, 230)
        )
        val problem = VpnState.error
        error.visibility = if (!active && problem != null) View.VISIBLE else View.GONE
        error.text = problem.orEmpty()
        findViewById<View>(R.id.tv_proxy_limits).visibility = if (active) View.VISIBLE else View.GONE
    }
}
