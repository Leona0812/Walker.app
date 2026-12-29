package com.walker.bridge

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 設定畫面：家人第一次安裝時按 1、2、3 就好，之後長輩不用打開這個 App。
 */
class MainActivity : Activity() {

    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        col.addView(TextView(this).apply {
            text = "助行器連線"
            textSize = 30f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#123"))
        })
        col.addView(TextView(this).apply {
            text = "第一次使用請依序按 1、2、3。設定好之後就不用再打開這個 App，" +
                   "用 Google 地圖步行導航時，助行器的 LED 會自動顯示左轉、右轉。"
            textSize = 17f
            setPadding(0, pad / 2, 0, pad)
        })

        status = TextView(this).apply {
            textSize = 20f
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.parseColor("#EEF3F6"))
            setTextColor(Color.parseColor("#123"))
        }
        col.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        fun button(label: String, color: String, onClick: () -> Unit) {
            col.addView(Button(this).apply {
                text = label
                textSize = 20f
                setAllCaps(false)
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor(color))
                setOnClickListener { onClick() }
            }, LinearLayout.LayoutParams(MATCH_PARENT, (64 * resources.displayMetrics.density).toInt()).apply {
                topMargin = pad
            })
        }

        button("1. 開啟「通知讀取」權限", "#1F7A4D") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        button("2. 允許藍牙", "#2A6FDB") { askBle() }
        button("3. 電池設定：不限制", "#6A4FB3") { askBattery() }
        button("測試：右轉 50 公尺", "#555555") { NavListener.instance?.testNav('r', 50) }
        button("測試：左轉 20 公尺", "#555555") { NavListener.instance?.testNav('l', 20) }
        button("測試：結束導航", "#555555") { NavListener.instance?.testNav('N', -1) }
        button("重新連線助行器", "#B34F1F") { NavListener.instance?.restartBle() }

        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() { super.onResume(); handler.post(refresh) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(refresh) }

    private val refresh = object : Runnable {
        override fun run() {
            val listenerOn = isListenerEnabled()
            val bleOk = hasBle()
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            val batteryOk = pm.isIgnoringBatteryOptimizations(packageName)
            status.text = buildString {
                appendLine("① 通知讀取：" + if (listenerOn) "✅ 已開啟" else "❌ 未開啟")
                appendLine("② 藍牙權限：" + if (bleOk) "✅ 已允許" else "❌ 未允許")
                appendLine("③ 電池不限制：" + if (batteryOk) "✅" else "⚠ 建議開啟")
                appendLine()
                appendLine("助行器：" + if (listenerOn) NavListener.bleStatus else "（先完成 ①）")
                appendLine("導航：" + NavListener.navStatus)
                if (NavListener.lastAlert.isNotEmpty()) appendLine("最近警示：" + NavListener.lastAlert)
                if (NavListener.lastNotifText.isNotEmpty()) append("地圖通知原文：" + NavListener.lastNotifText)
            }
            handler.postDelayed(this, 1000)
        }
    }

    private fun isListenerEnabled(): Boolean {
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        val me = ComponentName(this, NavListener::class.java).flattenToString()
        return flat.split(":").any { it == me }
    }

    private fun hasBle(): Boolean =
        if (Build.VERSION.SDK_INT >= 31)
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == android.content.pm.PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
        else
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun askBle() {
        val perms = if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        requestPermissions(perms, 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        NavListener.instance?.restartBle()
    }

    @android.annotation.SuppressLint("BatteryLife")
    private fun askBattery() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }
}
