package com.watchdns

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var toggleBtn: Button
    private lateinit var serverBtn: Button
    private val uiHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            val pad = dp(24)
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = "WatchDNS"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
        }

        statusText = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        }

        toggleBtn = Button(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isAllCaps = true
            setOnClickListener { onToggleClicked() }
        }

        val spacer = TextView(this).apply {
            height = dp(10)
        }

        serverBtn = Button(this).apply {
            setTextColor(Color.parseColor("#D0D0D0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            isAllCaps = false
            background = roundedBg("#1E1E1E", dp(20).toFloat())
            setOnClickListener { cycleServer() }
        }

        val btnParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(42)
        )
        val serverParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            dp(36)
        )

        root.addView(title)
        root.addView(statusText)
        root.addView(toggleBtn, btnParams)
        root.addView(spacer)
        root.addView(serverBtn, serverParams)
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 101)
        }

        updateUi()
    }

    override fun onResume() {
        super.onResume()
        updateUi()
    }

    private fun onToggleClicked() {
        if (DnsVpnService.isRunning) {
            val stopIntent = Intent(this, DnsVpnService::class.java).apply {
                action = DnsVpnService.ACTION_STOP
            }
            startService(stopIntent)
            uiHandler.postDelayed({ updateUi() }, 300)
        } else {
            val prep = VpnService.prepare(this)
            if (prep != null) {
                startActivityForResult(prep, 100)
            } else {
                startDnsVpn()
            }
        }
    }

    private fun startDnsVpn() {
        val intent = Intent(this, DnsVpnService::class.java).apply {
            action = DnsVpnService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        uiHandler.postDelayed({ updateUi() }, 300)
    }

    private fun cycleServer() {
        val prefs = getSharedPreferences("watchdns", Context.MODE_PRIVATE)
        val next = (prefs.getInt("server_idx", 0) + 1) % DnsVpnService.SERVERS.size
        prefs.edit().putInt("server_idx", next).apply()
        if (DnsVpnService.isRunning) {
            startDnsVpn()
        }
        updateUi()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 100 && resultCode == RESULT_OK) {
            startDnsVpn()
        }
    }

    private fun updateUi() {
        val prefs = getSharedPreferences("watchdns", Context.MODE_PRIVATE)
        val idx = prefs.getInt("server_idx", 0).coerceIn(0, DnsVpnService.SERVERS.lastIndex)
        val serverName = DnsVpnService.SERVERS[idx].first

        serverBtn.text = "Сервер: $serverName"

        if (DnsVpnService.isRunning) {
            statusText.text = "● Подключён"
            statusText.setTextColor(Color.parseColor("#4CAF50"))
            toggleBtn.text = "ОТКЛЮЧИТЬ"
            toggleBtn.background = roundedBg("#C62828", dp(24).toFloat())
        } else {
            statusText.text = "○ Отключён"
            statusText.setTextColor(Color.parseColor("#888888"))
            toggleBtn.text = "ПОДКЛЮЧИТЬ"
            toggleBtn.background = roundedBg("#1565C0", dp(24).toFloat())
        }
    }

    private fun roundedBg(hex: String, radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = radius
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }
}
