package com.sakthi.ultron

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var status: TextView
    private val fields = HashMap<String, EditText>()
    private lateinit var tamil: CheckBox

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun label(col: LinearLayout, t: String) {
        val v = TextView(this)
        v.text = t
        v.setTextColor(Color.parseColor("#8f6a6a"))
        v.textSize = 13f
        v.setPadding(0, dp(14), 0, dp(4))
        col.addView(v)
    }

    private fun field(col: LinearLayout, key: String, title: String, secret: Boolean, def: String) {
        label(col, title)
        val e = EditText(this)
        e.setText(prefs.getString(key, def))
        e.setTextColor(Color.parseColor("#f1dcdc"))
        e.setBackgroundColor(Color.parseColor("#140808"))
        e.setPadding(dp(12), dp(10), dp(12), dp(10))
        e.setSingleLine(true)
        if (secret) e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        col.addView(e)
        fields[key] = e
    }

    private fun button(col: LinearLayout, t: String, red: Boolean, action: () -> Unit) {
        val b = Button(this)
        b.text = t
        b.isAllCaps = false
        b.setTextColor(if (red) Color.parseColor("#1a0404") else Color.parseColor("#f1dcdc"))
        b.setBackgroundColor(if (red) Color.parseColor("#ff2b2b") else Color.parseColor("#2a1010"))
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(14)
        b.layoutParams = lp
        b.setOnClickListener { action() }
        col.addView(b)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("ultron", MODE_PRIVATE)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.parseColor("#080303"))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20), dp(40), dp(20), dp(40))
        scroll.addView(col)

        val title = TextView(this)
        title.text = "ULTRON"
        title.setTextColor(Color.parseColor("#ff2b2b"))
        title.textSize = 22f
        title.letterSpacing = 0.3f
        col.addView(title)

        status = TextView(this)
        status.setTextColor(Color.parseColor("#f1dcdc"))
        status.textSize = 15f
        status.setPadding(0, dp(10), 0, dp(6))
        col.addView(status)

        field(col, "proxy", "Proxy link (Cloudflare Worker)", false, "")
        field(col, "pass", "Passcode (ULTRON_PASS)", true, "")
        field(col, "model", "NVIDIA model", false, "nvidia/nemotron-3.5-lightning-30b-a3b")
        field(col, "who", "Your name (optional)", false, "")

        tamil = CheckBox(this)
        tamil.text = "Tamil mode (listen and speak Tamil)"
        tamil.setTextColor(Color.parseColor("#f1dcdc"))
        tamil.isChecked = prefs.getBoolean("ta", false)
        tamil.setPadding(0, dp(14), 0, 0)
        col.addView(tamil)

        button(col, "Start Ultron", true) { start() }
        button(col, "Talk now (test, no wake word)", false) {
            startService(Intent(this, UltronService::class.java).setAction(UltronService.ACTION_LISTEN))
        }
        button(col, "Stop Ultron", false) {
            stopService(Intent(this, UltronService::class.java))
            status.text = "Stopped."
        }
        button(col, "Battery settings (set Ultron to Unrestricted)", false) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }

        setContentView(scroll)
    }

    private val tick = object : Runnable {
        override fun run() {
            status.text = prefs.getString("status", "Not started")
            status.postDelayed(this, 700)
        }
    }

    override fun onResume() {
        super.onResume()
        tick.run()
    }

    override fun onPause() {
        status.removeCallbacks(tick)
        super.onPause()
    }

    private fun save() {
        val ed = prefs.edit()
        for ((k, v) in fields) ed.putString(k, v.text.toString().trim())
        ed.putBoolean("ta", tamil.isChecked)
        ed.apply()
    }

    private fun start() {
        save()
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else launch()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) launch()
        else status.text = "Microphone permission is required."
    }

    private fun launch() {
        startForegroundService(Intent(this, UltronService::class.java))
        status.text = "Starting..."
        status.postDelayed({ status.text = prefs.getString("status", "Running") }, 1500)
    }
}
