package com.sakthi.ultron

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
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
import android.graphics.Typeface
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
import android.widget.SeekBar
import android.speech.tts.TextToSpeech
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class OrbView(context: Context) : View(context) {
    var state = 0 // 0 off, 1 waiting, 2 listening, 3 thinking, 4 speaking
        set(v) { field = v; invalidate() }
    var bubble = false
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG)
    private val d = resources.displayMetrics.density
    private var spin = 0f
    private var last = 0L
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1000
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener { invalidate() }
    }

    init {
        line.style = Paint.Style.STROKE
        line.strokeCap = Paint.Cap.ROUND
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); last = 0L; anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }

    private fun al(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha shl 24)

    override fun onDraw(canvas: Canvas) {
        val now = System.nanoTime()
        val dt = if (last == 0L) 0f else (now - last) / 1e9f
        last = now
        val speed = when (state) { 2 -> 55f; 3 -> 150f; 4 -> 70f; 1 -> 20f; else -> 6f }
        spin += dt * speed

        val cx = width / 2f
        val cy = height / 2f
        val rad = Math.min(width, height) / 2f * (if (bubble) 0.92f else 1f)
        val sc = if (bubble) 0.5f else 1f
        val ink = Color.parseColor("#1B2333")
        val accent = if (state == 0) Color.parseColor("#B8C0CC") else Color.parseColor("#00B8D9")
        val lvl = if (state == 2) UltronService.level else 0f
        val wob = Math.abs(Math.sin(spin * 0.08)).toFloat()
        val amp = when (state) { 2 -> 0.08f + 0.30f * lvl; 4 -> 0.05f + 0.12f * wob; 3 -> 0.03f; 1 -> 0.04f * wob; else -> 0f }
        val r = rad * (if (bubble) 0.34f else 0.27f) * (1f + amp)
        if (bubble) {
            fill.shader = null
            fill.color = al(Color.BLACK, 40)
            canvas.drawCircle(cx, cy + 2f * d, rad, fill)
            fill.color = al(Color.WHITE, 245)
            canvas.drawCircle(cx, cy, rad * 0.97f, fill)
        }

        // HUD tick ring
        val tr = rad * 0.97f
        line.strokeWidth = 1.4f * d * sc
        for (i in 0 until 72) {
            val ang = Math.toRadians(i * 5.0 + spin * 0.15)
            val len = (if (i % 6 == 0) 10f else 5f) * d * sc
            line.color = al(ink, if (i % 6 == 0) 70 else 35)
            val c = Math.cos(ang).toFloat()
            val s = Math.sin(ang).toFloat()
            canvas.drawLine(cx + c * tr, cy + s * tr, cx + c * (tr - len), cy + s * (tr - len), line)
        }

        // tilted orbits with satellites
        val tilts = floatArrayOf(20f, 80f, 140f)
        val radii = floatArrayOf(rad * 0.84f, rad * 0.70f, rad * 0.56f)
        for (k in 0..2) {
            canvas.save()
            canvas.rotate(tilts[k] + spin * (if (k == 1) -0.12f else 0.10f), cx, cy)
            val ra = radii[k]
            val rb = ra * 0.36f
            line.strokeWidth = 1.2f * d * sc
            line.color = al(ink, 55)
            canvas.drawOval(RectF(cx - ra, cy - rb, cx + ra, cy + rb), line)
            val t = Math.toRadians(spin * (1.4 + k * 0.6) * (if (k == 1) -1 else 1) + k * 120.0)
            val sx = cx + (ra * Math.cos(t)).toFloat()
            val sy = cy + (rb * Math.sin(t)).toFloat()
            fill.shader = null
            fill.color = al(accent, 60)
            canvas.drawCircle(sx, sy, 9f * d * sc, fill)
            fill.color = accent
            canvas.drawCircle(sx, sy, 4.2f * d * sc, fill)
            canvas.restore()
        }

        // glowing core
        val cols = when (state) {
            2 -> intArrayOf(Color.parseColor("#FF8A6B"), Color.parseColor("#E5322D"))
            3 -> intArrayOf(Color.parseColor("#FFD08A"), Color.parseColor("#FF9A2B"))
            4 -> intArrayOf(Color.parseColor("#FF9DB8"), Color.parseColor("#E5322D"))
            1 -> intArrayOf(Color.parseColor("#FFB4A8"), Color.parseColor("#F26B5E"))
            else -> intArrayOf(Color.parseColor("#E9EDF2"), Color.parseColor("#C5CCD6"))
        }
        for (i in 3 downTo 1) {
            fill.shader = null
            fill.color = al(cols[1], 12 * (4 - i))
            canvas.drawCircle(cx, cy, r + rad * 0.07f * i, fill)
        }
        fill.shader = RadialGradient(cx - r * 0.3f, cy - r * 0.35f, r * 1.5f, cols[0], cols[1], Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, fill)
        fill.shader = null
        fill.color = al(Color.WHITE, 90)
        canvas.drawCircle(cx - r * 0.32f, cy - r * 0.36f, r * 0.16f, fill)
        if (state == 3) {
            line.color = accent
            line.strokeWidth = 4f * d
            val rr = r * 1.35f
            canvas.drawArc(RectF(cx - rr, cy - rr, cx + rr, cy + rr), spin * 2f, 110f, false, line)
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
    private lateinit var accBtn: Button
    private lateinit var creationBtn: Button
    private lateinit var screenBtn: Button
    private lateinit var pitchBar: SeekBar
    private lateinit var rateBar: SeekBar
    private var ttsTest: TextToSpeech? = null
    private var ttsOk = false
    private val fields = HashMap<String, EditText>()
    private var lang = "en"

    private val INK = Color.parseColor("#14161A")
    private val GRAY = Color.parseColor("#6B7280")
    private val BG = Color.parseColor("#F5F6F8")
    private val RED = Color.parseColor("#E5322D")
    private val DEFAULT_MODELS = "meta/llama-3.3-70b-instruct, nvidia/nemotron-3.5-lightning-30b-a3b"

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
        ttsTest = TextToSpeech(this) { st -> ttsOk = (st == TextToSpeech.SUCCESS) }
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
        title.text = "ULTRON"
        title.setTextColor(INK)
        title.textSize = 20f
        title.letterSpacing = 0.35f
        title.setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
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
        statusTv.setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        mainPage.addView(statusTv)

        hintTv = TextView(this)
        hintTv.setTextColor(GRAY)
        hintTv.textSize = 12f
        hintTv.gravity = Gravity.CENTER
        hintTv.setTypeface(Typeface.MONOSPACE)
        hintTv.setPadding(0, dp(4), 0, 0)
        mainPage.addView(hintTv)

        heardTv = TextView(this)
        heardTv.setTextColor(Color.parseColor("#9AA1AC"))
        heardTv.textSize = 12f
        heardTv.gravity = Gravity.CENTER
        heardTv.setTypeface(Typeface.MONOSPACE)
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
        creationBtn = button(mainPage, "Open last creation", false) { openLast() }
        creationBtn.visibility = View.GONE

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
        back.setTypeface(back.typeface, Typeface.BOLD)
        back.setOnClickListener { save(); showSettings(false) }
        sc.addView(back)

        val c1 = card(sc)
        field(c1, "proxy", "Proxy link (Cloudflare Worker)", false, "")
        field(c1, "pass", "Passcode (ULTRON_PASS)", true, "")
        field(c1, "who", "Your name", false, "")
        field(c1, "home", "Home city (for weather)", false, "")
        field(c1, "wake", "Wake word (add more with commas, e.g. ultron, jarvis)", false, "ultron")
        langBtn = button(c1, langLabel(), false) {
            lang = when (lang) { "en" -> "ta"; "ta" -> "auto"; else -> "en" }
            langBtn.text = langLabel()
        }

        val c3 = card(sc)
        val bh = TextView(this)
        bh.text = "Brain"
        bh.setTextColor(INK)
        bh.textSize = 16f
        c3.addView(bh)
        field(c3, "models", "Models, best first (comma separated)", false, DEFAULT_MODELS)
        button(c3, "Browse NVIDIA models", false) { browseModels() }
        button(c3, "Preset: Fast (quicker answers)", false) {
            fields["models"]?.setText("nvidia/nemotron-3.5-lightning-30b-a3b, meta/llama-3.3-70b-instruct")
        }
        button(c3, "Preset: Smart (better answers)", false) { fields["models"]?.setText(DEFAULT_MODELS) }

        val cv = card(sc)
        val vh = TextView(this)
        vh.text = "Voice"
        vh.setTextColor(INK)
        vh.textSize = 16f
        cv.addView(vh)
        label(cv, "Pitch (left = deeper)")
        pitchBar = SeekBar(this)
        pitchBar.max = 100
        pitchBar.progress = ((prefs.getFloat("pitch", 0.75f) - 0.4f) * 100f).toInt().coerceIn(0, 100)
        cv.addView(pitchBar)
        label(cv, "Speed")
        rateBar = SeekBar(this)
        rateBar.max = 100
        rateBar.progress = ((prefs.getFloat("rate", 1.0f) - 0.6f) / 0.009f).toInt().coerceIn(0, 100)
        cv.addView(rateBar)
        button(cv, "Choose voice", false) { chooseVoice() }
        button(cv, "Test voice", false) { testVoice() }

        val ca = card(sc)
        val ah = TextView(this)
        ah.text = "Full phone access"
        ah.setTextColor(INK)
        ah.textSize = 16f
        ca.addView(ah)
        accBtn = button(ca, "Accessibility", false) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button(ca, "Restricted settings help (open app info)", false) {
            Toast.makeText(this, "Tap the 3 dots at top right, choose Allow restricted settings, then enable Ultron under Accessibility.", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }

        val c1b = card(sc)
        button(c1b, "Save", true) { save(); showSettings(false) }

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

        button(c2, "Allow brightness control", false) {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")))
        }
        screenBtn = button(c2, "", false) {
            prefs.edit().putBoolean("wake_off", !prefs.getBoolean("wake_off", true)).apply()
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

    private fun browseModels() {
        val proxy = (fields["proxy"]?.text?.toString() ?: "").trim().trimEnd('/')
        val pass = (fields["pass"]?.text?.toString() ?: "").trim()
        if (proxy.isEmpty() || pass.isEmpty()) {
            Toast.makeText(this, "Fill proxy link and passcode first", Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, "Loading models...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val c = URL("$proxy/models").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 15000
                c.readTimeout = 20000
                c.doOutput = true
                c.setRequestProperty("X-Ultron-Pass", pass)
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write("{}".toByteArray()) }
                val txt = (if (c.responseCode in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                val arr = JSONObject(txt).getJSONArray("ids")
                val skip = Regex("embed|rerank|reward|guard|clip|parse|retriev|safety|stable|flux|sdxl|whisper|tts|riva|asr|vila|neva|cosmos|fuyu|kosmos|paligemma")
                val ids = ArrayList<CharSequence>()
                for (i in 0 until arr.length()) {
                    val id = arr.getString(i)
                    if (!skip.containsMatchIn(id.lowercase())) ids.add(id)
                }
                runOnUiThread {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Pick your main model")
                        .setItems(ids.toTypedArray()) { _, which ->
                            fields["models"]?.setText(ids[which].toString() + ", nvidia/nemotron-3.5-lightning-30b-a3b")
                        }.show()
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this@MainActivity, "Could not load models. Update the Worker code first.", Toast.LENGTH_LONG).show() }
            }
        }.start()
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
            statusTv.text = if (running) s.replace("...", "").uppercase() else "STOPPED"
            hintTv.text = if (running) "say the wake word or tap the orb" else "tap start to begin"
            val h = prefs.getString("heard", "") ?: ""
            heardTv.text = if (running && h.isNotEmpty()) "heard: $h" else ""
            val q = prefs.getString("last_q", "") ?: ""
            val a = prefs.getString("last_a", "") ?: ""
            convoTv.text = if (q.isEmpty()) "Your conversation will appear here." else "You:  $q\n\nUltron:  $a"
            go.text = if (running) "Stop Ultron" else "Start Ultron"
            go.background = round(if (running) RED else INK, 14)
            orb.state = when {
                !running -> 0
                s.contains("Listening") -> 2
                s.contains("Thinking") || s.contains("Looking") || s.contains("Working") || s.contains("Sending") || s.contains("Creating") || s.contains("Writing") || s.contains("Building") -> 3
                s.contains("Speaking") -> 4
                else -> 1
            }
            overlayBtn.text = "Display over other apps: " + (if (Settings.canDrawOverlays(this@MainActivity)) "ON \u2713" else "OFF (tap to allow)")
            val lu = prefs.getString("last_uri", "") ?: ""
            creationBtn.visibility = if (lu.isEmpty()) View.GONE else View.VISIBLE
            creationBtn.text = "Open last creation: " + (prefs.getString("last_name", "") ?: "")
            screenBtn.text = "Listen when screen is off: " + (if (prefs.getBoolean("wake_off", true)) "ON" else "OFF (saves battery)")
            accBtn.text = "Full phone access: " + (if (accessOn()) "ON \u2713" else "OFF (tap to enable)")
            statusTv.postDelayed(this, 600)
        }
    }

    private fun openLast() {
        val u = prefs.getString("last_uri", "") ?: ""
        if (u.isEmpty()) return
        val mime = prefs.getString("last_mime", "*/*") ?: "*/*"
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(u), mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: Exception) {
            Toast.makeText(this, "No app can open this file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun accessOn(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return s.contains("$packageName/")
    }

    private fun bubbleSignal(action: String) {
        if (prefs.getBoolean("running", false)) {
            try { startService(Intent(this, UltronService::class.java).setAction(action)) } catch (e: Exception) {}
        }
    }

    private fun chooseVoice() {
        val t = ttsTest
        if (t == null || !ttsOk) {
            Toast.makeText(this, "Voice engine is not ready yet", Toast.LENGTH_SHORT).show()
            return
        }
        val vs = (t.voices ?: emptySet()).filter { it.locale.language == "en" }.sortedBy { it.name }
        if (vs.isEmpty()) {
            Toast.makeText(this, "No English voices found. Install Google Text-to-speech voices in Android settings.", Toast.LENGTH_LONG).show()
            return
        }
        val names = vs.map { (it.name + "  (" + it.locale.displayCountry + (if (it.isNetworkConnectionRequired) ", online" else "") + ")") as CharSequence }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pick a voice")
            .setItems(names) { _, which ->
                prefs.edit().putString("voice", vs[which].name).apply()
                testVoice()
            }.show()
    }

    private fun testVoice() {
        val t = ttsTest
        if (t == null || !ttsOk) return
        val vn = prefs.getString("voice", "") ?: ""
        if (vn.isNotEmpty()) {
            val v = t.voices?.firstOrNull { it.name == vn }
            if (v != null) t.voice = v
        }
        t.setPitch(0.4f + pitchBar.progress / 100f)
        t.setSpeechRate(0.6f + rateBar.progress * 0.009f)
        t.speak("Hey! This is how I sound now. Pretty good, right?", TextToSpeech.QUEUE_FLUSH, null, "test")
    }

    override fun onResume() {
        super.onResume()
        prefs.edit().putBoolean("app_visible", true).apply()
        bubbleSignal(UltronService.ACTION_HIDE_BUBBLE)
        tick.run()
    }

    override fun onPause() {
        statusTv.removeCallbacks(tick)
        prefs.edit().putBoolean("app_visible", false).apply()
        bubbleSignal(UltronService.ACTION_SHOW_BUBBLE)
        super.onPause()
    }

    override fun onDestroy() {
        try { ttsTest?.shutdown() } catch (e: Exception) {}
        super.onDestroy()
    }

    private fun save() {
        val ed = prefs.edit()
        for ((k, v) in fields) ed.putString(k, v.text.toString().trim())
        ed.putString("lang", lang)
        ed.putFloat("pitch", 0.4f + pitchBar.progress / 100f)
        ed.putFloat("rate", 0.6f + rateBar.progress * 0.009f)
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
        else statusTv.text = "MICROPHONE PERMISSION NEEDED"
    }

    private fun launch() {
        startForegroundService(Intent(this, UltronService::class.java))
    }
}
