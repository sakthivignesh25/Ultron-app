package com.sakthi.ultron

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class OrbView(context: Context) : View(context) {
    var state = 0 // 0 off, 1 waiting, 2 listening, 3 thinking, 4 speaking
        set(v) { field = v; invalidate() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG)
    private var phase = 0f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2200
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { phase = it.animatedValue as Float; invalidate() }
    }

    init {
        stroke.style = Paint.Style.STROKE
        stroke.strokeCap = Paint.Cap.ROUND
        stroke.strokeWidth = 6f * resources.displayMetrics.density
        stroke.color = Color.parseColor("#FF9A2B")
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val base = Math.min(width, height) * 0.22f
        val s = (Math.sin(phase * 2.0 * Math.PI) * 0.5 + 0.5).toFloat()
        val amp = when (state) { 2 -> 0.12f; 4 -> 0.16f; 3 -> 0.05f; 1 -> 0.05f; else -> 0f }
        val r = base * (1f + amp * s)
        val cols = when (state) {
            2 -> intArrayOf(Color.parseColor("#FF8A6B"), Color.parseColor("#E5322D"))
            3 -> intArrayOf(Color.parseColor("#FFD08A"), Color.parseColor("#FF9A2B"))
            4 -> intArrayOf(Color.parseColor("#FF9DB8"), Color.parseColor("#E5322D"))
            1 -> intArrayOf(Color.parseColor("#FFB4A8"), Color.parseColor("#F26B5E"))
            else -> intArrayOf(Color.parseColor("#E9EDF2"), Color.parseColor("#C5CCD6"))
        }
        val glow = cols[1]
        for (i in 3 downTo 1) {
            fill.shader = null
            fill.color = (glow and 0x00FFFFFF) or ((14 * (4 - i)) shl 24)
            canvas.drawCircle(cx, cy, r + base * 0.28f * i * (0.7f + 0.3f * s), fill)
        }
        fill.shader = RadialGradient(cx - r * 0.3f, cy - r * 0.35f, r * 1.5f, cols[0], cols[1], Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, fill)
        fill.shader = null
        if (state == 3) {
            val rr = r * 1.3f
            canvas.drawArc(RectF(cx - rr, cy - rr, cx + rr, cy + rr), phase * 360f, 100f, false, stroke)
        }
    }
}

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var orb: OrbView
    private lateinit var statusTv: TextView
    private lateinit var hintTv: TextView
    private lateinit var heardTv: TextView
    private lateinit var convoTv: TextView
    private lateinit var go: Button
    private lateinit var mainPage: LinearLayout
    private lateinit var settingsPage: ScrollView
    private lateinit var overlayBtn: Button
    private lateinit var langBtn: Button
    private val fields = HashMap<String, EditText>()
    private var lang = "en"

    private val INK = Color.parseColor("#14161A")
    private val GRAY = Color.parseColor("#6B7280")
    private val BG = Color.parseColor("#F5F6F8")
    private val RED = Color.parseColor("#E5322D")

    private fun dp(x: Int) = (x * resources.displayMetrics.density).toInt()

    private fun round(color: Int, r: Int): GradientDrawable {
        val g = GradientDrawable()
        g.setColor(color)
        g.cornerRadius = dp(r).toFloat()
        return g
    }

    private fun card(parent: LinearLayout): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.background = round(Color.WHITE, 18)
        c.elevation = dp(2).toFloat()
        c.setPadding(dp(16), dp(14), dp(16), dp(16))
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(14)
        c.layoutParams = lp
        parent.addView(c)
        return c
    }

    private fun label(parent: LinearLayout, t: String) {
        val v = TextView(this)
        v.text = t
        v.setTextColor(GRAY)
        v.textSize = 13f
        v.setPadding(0, dp(12), 0, dp(4))
        parent.addView(v)
    }

    private fun field(parent: LinearLayout, key: String, title: String, secret: Boolean, def: String) {
        label(parent, title)
        val e = EditText(this)
        e.setText(prefs.getString(key, def))
        e.setTextColor(INK)
        e.background = round(Color.parseColor("#F0F2F5"), 12)
        e.setPadding(dp(14), dp(12), dp(14), dp(12))
        e.setSingleLine(true)
        if (secret) e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        parent.addView(e)
        fields[key] = e
    }

    private fun button(parent: LinearLayout, t: String, dark: Boolean, action: () -> Unit): Button {
        val b = Button(this)
        b.text = t
        b.isAllCaps = false
        b.textSize = 15f
        b.setTextColor(if (dark) Color.WHITE else INK)
        b.background = round(if (dark) INK else Color.parseColor("#EEF0F3"), 14)
        b.stateListAnimator = null
        val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52))
        lp.topMargin = dp(12)
        b.layoutParams = lp
        b.setOnClickListener { action() }
        parent.addView(b)
        return b
    }

    private fun langLabel() = when (lang) { "ta" -> "Language: Tamil"; "auto" -> "Language: Auto (English + Tamil)"; else -> "Language: English" }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("ultron", MODE_PRIVATE)
        lang = prefs.getString("lang", "en") ?: "en"

        val root = FrameLayout(this)
        root.setBackgroundColor(BG)

        /* ---------- main page ---------- */
        mainPage = LinearLayout(this)
        mainPage.orientation = LinearLayout.VERTICAL
        mainPage.setPadding(dp(20), dp(40), dp(20), dp(24))

        val top = LinearLayout(this)
        top.orientation = LinearLayout.HORIZONTAL
        top.gravity = Gravity.CENTER_VERTICAL
        val title = TextView(this)
        title.text = "Ultron"
        title.setTextColor(INK)
        title.textSize = 24f
        title.setTypeface(title.typeface, android.graphics.Typeface.BOLD)
        top.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val gear = TextView(this)
        gear.text = "\u2699"
        gear.setTextColor(GRAY)
        gear.textSize = 28f
        gear.setPadding(dp(12), 0, dp(4), 0)
        gear.setOnClickListener { showSettings(true) }
        top.addView(gear)
        mainPage.addView(top)

        orb = OrbView(this)
        orb.setOnClickListener { orbTap() }
        mainPage.addView(orb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        statusTv = TextView(this)
        statusTv.setTextColor(INK)
        statusTv.textSize = 22f
        statusTv.gravity = Gravity.CENTER
        mainPage.addView(statusTv)

        hintTv = TextView(this)
        hintTv.setTextColor(GRAY)
        hintTv.textSize = 13f
        hintTv.gravity = Gravity.CENTER
        hintTv.setPadding(0, dp(4), 0, 0)
        mainPage.addView(hintTv)

        heardTv = TextView(this)
        heardTv.setTextColor(Color.parseColor("#9AA1AC"))
        heardTv.textSize = 12f
        heardTv.gravity = Gravity.CENTER
        heardTv.setPadding(0, dp(2), 0, dp(8))
        mainPage.addView(heardTv)

        val convoCard = LinearLayout(this)
        convoCard.orientation = LinearLayout.VERTICAL
        convoCard.background = round(Color.WHITE, 18)
        convoCard.elevation = dp(2).toFloat()
        convoCard.setPadding(dp(16), dp(12), dp(16), dp(12))
        convoTv = TextView(this)
        convoTv.setTextColor(INK)
        convoTv.textSize = 14f
        convoCard.addView(convoTv)
        val clp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        clp.bottomMargin = dp(8)
        mainPage.addView(convoCard, clp)

        go = button(mainPage, "Start Ultron", true) { toggle() }
        root.addView(mainPage, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        /* ---------- settings page ---------- */
        settingsPage = ScrollView(this)
        settingsPage.setBackgroundColor(BG)
        val sc = LinearLayout(this)
        sc.orientation = LinearLayout.VERTICAL
        sc.setPadding(dp(20), dp(40), dp(20), dp(40))
        settingsPage.addView(sc)

        val back = TextView(this)
        back.text = "\u2039  Settings"
        back.setTextColor(INK)
        back.textSize = 22f
        back.setTypeface(back.typeface, android.graphics.Typeface.BOLD)
        back.setOnClickListener { save(); showSettings(false) }
        sc.addView(back)

        val c1 = card(sc)
        field(c1, "proxy", "Proxy link (Cloudflare Worker)", false, "")
        field(c1, "pass", "Passcode (ULTRON_PASS)", true, "")
        field(c1, "model", "NVIDIA model", false, "nvidia/nemotron-3.5-lightning-30b-a3b")
        field(c1, "who", "Your name (optional)", false, "")
        field(c1, "wake", "Wake word (add more with commas, e.g. ultron, jarvis)", false, "ultron")
        langBtn = button(c1, langLabel(), false) {
            lang = when (lang) { "en" -> "ta"; "ta" -> "auto"; else -> "en" }
            langBtn.text = langLabel()
        }
        button(c1, "Save", true) { save(); showSettings(false) }

        val c2 = card(sc)
        val ph = TextView(this)
        ph.text = "Phone control"
        ph.setTextColor(INK)
        ph.textSize = 16f
        c2.addView(ph)
        overlayBtn = button(c2, "Display over other apps", false) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        button(c2, "Battery: set Unrestricted", false) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
        button(c2, "App permissions (contacts, phone, pop-ups)", false) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        settingsPage.visibility = View.GONE
        root.addView(settingsPage, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)

        if (prefs.getString("proxy", "").isNullOrEmpty()) showSettings(true)
    }

    private fun showSettings(on: Boolean) {
        settingsPage.visibility = if (on) View.VISIBLE else View.GONE
        mainPage.visibility = if (on) View.GONE else View.VISIBLE
    }

    override fun onBackPressed() {
        if (settingsPage.visibility == View.VISIBLE) showSettings(false) else super.onBackPressed()
    }

    private fun orbTap() {
        if (prefs.getBoolean("running", false)) {
            startService(Intent(this, UltronService::class.java).setAction(UltronService.ACTION_LISTEN))
        } else {
            start()
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val running = prefs.getBoolean("running", false)
            val s = prefs.getString("status", "Not started") ?: ""
            statusTv.text = if (running) s.replace("...", "") else "Stopped"
            hintTv.text = if (running) "Say the wake word, or tap the orb to talk" else "Tap Start to begin"
            val h = prefs.getString("heard", "") ?: ""
            heardTv.text = if (running && h.isNotEmpty()) "Heard: $h" else ""
            val q = prefs.getString("last_q", "") ?: ""
            val a = prefs.getString("last_a", "") ?: ""
            convoTv.text = if (q.isEmpty()) "Your conversation will appear here." else "You:  $q\n\nUltron:  $a"
            go.text = if (running) "Stop Ultron" else "Start Ultron"
            go.background = round(if (running) RED else INK, 14)
            orb.state = when {
                !running -> 0
                s.contains("Listening") -> 2
                s.contains("Thinking") -> 3
                s.contains("Speaking") -> 4
                else -> 1
            }
            overlayBtn.text = "Display over other apps: " + (if (Settings.canDrawOverlays(this@MainActivity)) "ON \u2713" else "OFF (tap to allow)")
            statusTv.postDelayed(this, 600)
        }
    }

    override fun onResume() {
        super.onResume()
        tick.run()
    }

    override fun onPause() {
        statusTv.removeCallbacks(tick)
        super.onPause()
    }

    private fun save() {
        val ed = prefs.edit()
        for ((k, v) in fields) ed.putString(k, v.text.toString().trim())
        ed.putString("lang", lang)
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
        else statusTv.text = "Microphone permission is required"
    }

    private fun launch() {
        startForegroundService(Intent(this, UltronService::class.java))
    }
}
