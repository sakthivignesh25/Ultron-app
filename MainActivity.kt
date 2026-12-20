package com.sakthi.ultron

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var orb: View
    private lateinit var status: TextView
    private lateinit var heard: TextView
    private lateinit var convo: TextView
    private lateinit var go: Button
    private lateinit var box: LinearLayout
    private lateinit var tamil: CheckBox
    private val fields = HashMap<String, EditText>()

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

    private fun button(col: LinearLayout, t: String, red: Boolean, action: () -> Unit): Button {
        val b = Button(this)
        b.text = t
        b.isAllCaps = false
        b.setTextColor(if (red) Color.parseColor("#1a0404") else Color.parseColor("#f1dcdc"))
        b.setBackgroundColor(if (red) Color.parseColor("#ff2b2b") else Color.parseColor("#2a1010"))
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(12)
        b.layoutParams = lp
        b.setOnClickListener { action() }
        col.addView(b)
        return b
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("ultron", MODE_PRIVATE)

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.parseColor("#080303"))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(20), dp(36), dp(20), dp(40))
        scroll.addView(col)

        val title = TextView(this)
        title.text = "ULTRON"
        title.setTextColor(Color.parseColor("#ff2b2b"))
        title.textSize = 20f
        title.letterSpacing = 0.35f
        title.gravity = Gravity.CENTER
        col.addView(title)

        orb = View(this)
        val g = GradientDrawable()
        g.shape = GradientDrawable.OVAL
        g.setColor(Color.parseColor("#3a2a2a"))
        orb.background = g
        val olp = LinearLayout.LayoutParams(dp(110), dp(110))
        olp.gravity = Gravity.CENTER_HORIZONTAL
        olp.topMargin = dp(24)
        olp.bottomMargin = dp(18)
        orb.layoutParams = olp
        col.addView(orb)

        status = TextView(this)
        status.setTextColor(Color.parseColor("#f1dcdc"))
        status.textSize = 18f
        status.gravity = Gravity.CENTER
        col.addView(status)

        heard = TextView(this)
        heard.setTextColor(Color.parseColor("#7a5a5a"))
        heard.textSize = 13f
        heard.gravity = Gravity.CENTER
        heard.setPadding(0, dp(6), 0, dp(6))
        col.addView(heard)

        convo = TextView(this)
        convo.setTextColor(Color.parseColor("#d9c4c4"))
        convo.textSize = 14f
        convo.setPadding(0, dp(10), 0, dp(6))
        col.addView(convo)

        go = button(col, "Start Ultron", true) { toggle() }
        button(col, "Talk now (no wake word)", false) {
            startService(Intent(this, UltronService::class.java).setAction(UltronService.ACTION_LISTEN))
        }

        val head = TextView(this)
        head.text = "Settings and permissions  \u25BE"
        head.setTextColor(Color.parseColor("#ff2b2b"))
        head.textSize = 15f
        head.setPadding(0, dp(26), 0, dp(6))
        col.addView(head)

        box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        col.addView(box)
        head.setOnClickListener {
            box.visibility = if (box.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }

        field(box, "proxy", "Proxy link (Cloudflare Worker)", false, "")
        field(box, "pass", "Passcode (ULTRON_PASS)", true, "")
        field(box, "model", "NVIDIA model", false, "nvidia/nemotron-3.5-lightning-30b-a3b")
        field(box, "who", "Your name (optional)", false, "")
        field(box, "wake", "Wake word (add more with commas, e.g. ultron, jarvis)", false, "ultron")

        tamil = CheckBox(this)
        tamil.text = "Tamil mode (listen and speak Tamil)"
        tamil.setTextColor(Color.parseColor("#f1dcdc"))
        tamil.isChecked = prefs.getBoolean("ta", false)
        tamil.setPadding(0, dp(14), 0, 0)
        box.addView(tamil)

        button(box, "Save settings", false) { save(); status.text = "Saved." }
        button(box, "1. Allow phone control (display over other apps)", false) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        button(box, "2. Battery: set Unrestricted", false) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        button(box, "3. App permissions (contacts, phone, pop-ups)", false) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        if (!prefs.getString("proxy", "").isNullOrEmpty()) box.visibility = View.GONE

        setContentView(scroll)
    }

    private fun paint(s: String, running: Boolean) {
        val c = when {
            !running -> "#3a2a2a"
            s.contains("Thinking") -> "#ff9a2b"
            s.contains("Listening") || s.contains("Speaking") -> "#ff2b2b"
            else -> "#7a1a1a"
        }
        (orb.background as GradientDrawable).setColor(Color.parseColor(c))
    }

    private val tick = object : Runnable {
        override fun run() {
            val running = prefs.getBoolean("running", false)
            val s = prefs.getString("status", "Not started") ?: ""
            status.text = if (running) s else "Stopped. Tap Start."
            val h = prefs.getString("heard", "") ?: ""
            heard.text = if (running && h.isNotEmpty()) "Heard: $h" else ""
            val q = prefs.getString("last_q", "") ?: ""
            val a = prefs.getString("last_a", "") ?: ""
            convo.text = if (q.isEmpty()) "" else "You: $q\nUltron: $a"
            go.text = if (running) "Stop Ultron" else "Start Ultron"
            paint(s, running)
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

    private fun toggle() {
        if (prefs.getBoolean("running", false)) {
            stopService(Intent(this, UltronService::class.java))
            prefs.edit().putBoolean("running", false).apply()
        } else {
            start()
        }
    }

    private fun start() {
        save()
        val want = ArrayList<String>()
        want.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) want.add(Manifest.permission.POST_NOTIFICATIONS)
        want.add(Manifest.permission.READ_CONTACTS)
        want.add(Manifest.permission.CALL_PHONE)
        val need = want.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1) else launch()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) launch()
        else status.text = "Microphone permission is required."
    }

    private fun launch() {
        startForegroundService(Intent(this, UltronService::class.java))
    }
}
