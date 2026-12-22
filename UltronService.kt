package com.sakthi.ultron

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.SearchManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.provider.CalendarContract
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Base64
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/* =====================================================================
   Accessibility "hands": taps, types, scrolls and reads the screen
   ===================================================================== */
class UltronAccess : AccessibilityService() {

    companion object {
        @Volatile var inst: UltronAccess? = null
        private val blockedPkg = Regex("paisa|phonepe|paytm|bhim|gpay|upi|bank|sbi|hdfc|icici|axis|kotak|cred|wallet|mobikwik|amazonpay|razorpay|npci|payments|finance|trading|zerodha|groww|upstox|dhan|angelone")
    }

    private val nodes = ArrayList<AccessibilityNodeInfo>()
    private val labels = ArrayList<String>()

    override fun onServiceConnected() { super.onServiceConnected(); inst = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(intent: Intent?): Boolean { inst = null; return super.onUnbind(intent) }
    override fun onDestroy() { inst = null; super.onDestroy() }

    fun screenText(): String {
        nodes.clear()
        labels.clear()
        val root = rootInActiveWindow ?: return "NO_SCREEN"
        val pkg = root.packageName?.toString() ?: ""
        if (blockedPkg.containsMatchIn(pkg.lowercase())) return "BLOCKED_APP"
        val sb = StringBuilder("App: $pkg\n")
        walk(root, sb)
        return sb.toString()
    }

    private fun walk(n: AccessibilityNodeInfo?, sb: StringBuilder) {
        if (n == null || nodes.size >= 80) return
        if (n.isVisibleToUser) {
            var label = ""
            if (!n.isPassword) {
                label = n.text?.toString() ?: ""
                if (label.isEmpty()) label = n.contentDescription?.toString() ?: ""
                if (label.isEmpty() && n.isEditable) label = n.hintText?.toString() ?: ""
            }
            label = label.replace("\n", " ").trim()
            if (label.isNotEmpty() || n.isEditable || n.isScrollable) {
                val kind = when {
                    n.isPassword -> "password-field"
                    n.isEditable -> "input"
                    n.isClickable -> "button"
                    n.isScrollable -> "list"
                    else -> "text"
                }
                nodes.add(n)
                labels.add(label)
                sb.append("[").append(nodes.size - 1).append("] ").append(kind).append(" \"").append(label.take(80)).append("\"\n")
            }
        }
        for (i in 0 until n.childCount) walk(n.getChild(i), sb)
    }

    fun labelOf(i: Int): String = labels.getOrNull(i) ?: ""

    private fun climbClick(start: AccessibilityNodeInfo?): Boolean {
        var cur = start
        var hops = 0
        while (cur != null && hops < 7) {
            if (cur.isClickable && cur.isEnabled) return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            cur = cur.parent
            hops++
        }
        return false
    }

    private fun tap(n: AccessibilityNodeInfo): Boolean {
        val r = Rect()
        n.getBoundsInScreen(r)
        if (r.isEmpty) return false
        val p = Path()
        p.moveTo(r.exactCenterX(), r.exactCenterY())
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0L, 60L)).build()
        return dispatchGesture(g, null, null)
    }

    fun clickIndex(i: Int): Boolean {
        val n = nodes.getOrNull(i) ?: return false
        if (climbClick(n)) return true
        return tap(n)
    }

    fun findByLabel(label: String, exact: Boolean): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val want = label.lowercase()
        val stack = ArrayList<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeAt(stack.size - 1)
            if (n.isVisibleToUser) {
                val a = (n.text?.toString() ?: "").lowercase().trim()
                val b = (n.contentDescription?.toString() ?: "").lowercase().trim()
                val hit = if (exact) (a == want || b == want) else (a.contains(want) || b.contains(want))
                if (hit) return n
            }
            for (i in n.childCount - 1 downTo 0) {
                val c = n.getChild(i)
                if (c != null) stack.add(c)
            }
        }
        return null
    }

    fun waitClick(label: String, exact: Boolean, timeoutMs: Long): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val n = findByLabel(label, exact)
            if (n != null && (climbClick(n) || tap(n))) return true
            try { Thread.sleep(500) } catch (e: Exception) {}
        }
        return false
    }

    private fun firstEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val stack = ArrayList<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeAt(stack.size - 1)
            if (n.isEditable && n.isVisibleToUser && !n.isPassword) return n
            for (i in n.childCount - 1 downTo 0) {
                val c = n.getChild(i)
                if (c != null) stack.add(c)
            }
        }
        return null
    }

    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        var target: AccessibilityNodeInfo? = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (target == null || !target.isEditable) target = firstEditable(root)
        val t = target ?: return false
        if (t.isPassword) return false
        val b = Bundle()
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return t.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
    }

    fun pressEnter(): Boolean {
        val root = rootInActiveWindow ?: return false
        val t = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: firstEditable(root) ?: return false
        if (Build.VERSION.SDK_INT >= 30)
            return t.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return false
    }

    fun scroll(down: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val stack = ArrayList<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeAt(stack.size - 1)
            if (n.isScrollable && n.isVisibleToUser)
                return n.performAction(if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            for (i in n.childCount - 1 downTo 0) {
                val c = n.getChild(i)
                if (c != null) stack.add(c)
            }
        }
        return false
    }

    fun global(cmd: String): Boolean = when (cmd) {
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        "lock" -> performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        "screenshot" -> performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        else -> false
    }
}

/* =====================================================================
   Main background service
   ===================================================================== */
class UltronService : Service(), TextToSpeech.OnInitListener {

    private class Hit(val name: String, val number: String, val score: Int)
    private class Resp(val say: String, val act: JSONObject?)

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val audioIo = Executors.newSingleThreadExecutor()
    private val agentIo = Executors.newSingleThreadExecutor()
    private lateinit var prefs: SharedPreferences
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var running = false
    @Volatile private var capturing = false
    @Volatile private var gen = 0
    @Volatile private var agentGen = 0
    private var listenAfter = false
    private var pending: (() -> Unit)? = null
    private var afterAction: (() -> Unit)? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val history = ArrayList<Pair<String, String>>()
    private var voskModel: Model? = null
    private var speechService: SpeechService? = null
    private var uttPending = 0
    private var streamOpen = false
    private var spokenLen = 0
    private var spokeAny = false
    private var bubbleBox: FrameLayout? = null
    private var bubbleOrb: OrbView? = null
    @Volatile private var maxTok = 450
    private var screenReceiver: BroadcastReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("ultron", Context.MODE_PRIVATE)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Ultron", NotificationManager.IMPORTANCE_LOW))
        tts = TextToSpeech(this, this)
        registerScreen()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ultron:wake")
        wakeLock?.acquire()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_LISTEN -> { if (running) main.post { forceListen() }; return START_STICKY }
            ACTION_SHOW_BUBBLE -> {
                if (!running) { stopSelf(); return START_NOT_STICKY }
                main.post { showBubble() }
                return START_STICKY
            }
            ACTION_HIDE_BUBBLE -> {
                if (!running) { stopSelf(); return START_NOT_STICKY }
                main.post { hideBubble() }
                return START_STICKY
            }
        }
        try {
            val n = notif("Starting...")
            if (Build.VERSION.SDK_INT >= 30) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            else startForeground(ID, n)
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        prefs.edit().putBoolean("running", true).apply()
        main.post {
            startWake()
            if (!prefs.getBoolean("app_visible", true)) showBubble()
        }
        return START_STICKY
    }

    override fun onInit(statusCode: Int) {
        ttsReady = statusCode == TextToSpeech.SUCCESS
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { main.post { uttDone() } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { main.post { uttDone() } }
        })
    }

    private fun notif(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stopPi = PendingIntent.getService(this, 1,
            Intent(this, UltronService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Ultron")
            .setContentText(text)
            .setContentIntent(pi)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_pause, "Stop", stopPi).build())
            .setOngoing(true)
            .build()
    }

    private fun stateOf(t: String): Int = when {
        t.contains("Listening") -> 2
        t.contains("Thinking") || t.contains("Looking") || t.contains("Working") || t.contains("Sending") || t.contains("Creating") || t.contains("Writing") || t.contains("Building") -> 3
        t.contains("Speaking") -> 4
        else -> 1
    }

    private fun update(text: String) {
        prefs.edit().putString("status", text).apply()
        getSystemService(NotificationManager::class.java).notify(ID, notif(text))
        val st = stateOf(text)
        main.post { bubbleOrb?.state = st }
    }

    private fun lang() = prefs.getString("lang", "en") ?: "en"

    /* ---------- helpers ---------- */
    private fun lev(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]
            dp[0] = i
            for (j in 1..b.length) {
                val tmp = dp[j]
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return dp[b.length]
    }

    private fun wakeTargets(): List<String> {
        val t = prefs.getString("wake", "ultron")!!.lowercase().split(",")
            .map { it.replace(Regex("[^a-z]"), "") }.filter { it.length >= 3 }
        return if (t.isEmpty()) listOf("ultron") else t
    }

    private fun isWake(text: String): Boolean {
        val words = text.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        val cands = ArrayList<String>()
        for (i in words.indices) {
            cands.add(words[i])
            if (i + 1 < words.size) cands.add(words[i] + words[i + 1])
            if (i + 2 < words.size) cands.add(words[i] + words[i + 1] + words[i + 2])
        }
        for (t in wakeTargets()) {
            for (c in cands) {
                if (c.length < 3 || Math.abs(c.length - t.length) > 3) continue
                val limit = if (t.length >= 6) 2 else 1
                if (lev(c, t) <= limit) return true
            }
        }
        return false
    }

    /* ---------- wake word (offline, Vosk) ---------- */
    private fun stopWake() {
        val s = speechService
        speechService = null
        try { s?.stop() } catch (e: Exception) {}
        try { s?.shutdown() } catch (e: Exception) {}
    }

    private fun startWake() {
        if (!running) return
        if (speechService != null) return
        if (voskModel != null) { beginWake(); return }
        update("Loading wake word model (first time takes a while)...")
        StorageService.unpack(this, "model", "model",
            { m: Model -> voskModel = m; main.post { beginWake() } },
            { e: IOException -> main.post { update("Model error: " + (e.message ?: e.toString())) } })
    }

    private fun beginWake() {
        if (!running || speechService != null) return
        val m = voskModel ?: return
        try {
            val ss = SpeechService(Recognizer(m, 16000.0f), 16000.0f)
            speechService = ss
            ss.startListening(object : VoskListener {
                override fun onPartialResult(h: String?) { heard(h) }
                override fun onResult(h: String?) { heard(h) }
                override fun onFinalResult(h: String?) { heard(h) }
                override fun onError(e: Exception?) { main.post { update("Wake word error: " + (e?.message ?: "unknown")) } }
                override fun onTimeout() {}
            })
            update("Say \"" + wakeTargets()[0] + "\"")
        } catch (e: Exception) {
            update("Wake word error: " + (e.message ?: e.toString()))
        }
    }

    private fun heard(h: String?) {
        if (h == null || speechService == null) return
        val t = try {
            val o = JSONObject(h)
            o.optString("text", o.optString("partial", ""))
        } catch (e: Exception) { h }
        if (t.isBlank()) return
        prefs.edit().putString("heard", t).apply()
        if (isWake(t)) main.post { onWake() }
    }

    private fun onWake() {
        if (!running || speechService == null) return
        startCapture(false)
    }

    private fun forceListen() {
        gen++
        agentGen++
        capturing = false
        listenAfter = false
        pending = null
        afterAction = null
        uttPending = 0
        streamOpen = false
        try { tts?.stop() } catch (e: Exception) {}
        startCapture(false)
    }

    /* ---------- own microphone capture + cloud speech-to-text ---------- */
    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 60)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 110)
            main.postDelayed({ try { tg.release() } catch (e: Exception) {} }, 500)
        } catch (e: Exception) {}
    }

    private fun startCapture(isFollow: Boolean) {
        if (!running) return
        stopWake()
        val my = ++gen
        update(if (isFollow) "Listening (follow-up)..." else "Listening...")
        main.postDelayed({
            if (!running || my != gen) return@postDelayed
            if (!isFollow) beep()
            capturing = true
            audioIo.execute {
                try { Thread.sleep(if (isFollow) 120 else 300) } catch (e: Exception) {}
                val pcm = try { capture(if (isFollow) 7000L else 8000L, my) } catch (e: Exception) { null }
                capturing = false
                main.post { onCaptured(pcm, isFollow, my) }
            }
        }, if (isFollow) 650 else 450)
    }

    private fun capture(idleLimitMs: Long, my: Int): ByteArray? {
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate / 5 * 2) * 2)
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
        val out = ByteArrayOutputStream()
        val buf = ShortArray(rate / 50)
        try {
            rec.startRecording()
            val start = System.currentTimeMillis()
            var noise = 0.0
            var noiseN = 0
            var speechStart = -1L
            var lastVoice = -1L
            var above = 0
            while (running && capturing && my == gen) {
                val n = rec.read(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                val bb = ByteArray(n * 2)
                var sum = 0.0
                for (i in 0 until n) {
                    val s = buf[i].toInt()
                    bb[2 * i] = (s and 0xff).toByte()
                    bb[2 * i + 1] = ((s shr 8) and 0xff).toByte()
                    sum += (s * s).toDouble()
                }
                out.write(bb)
                val rms = Math.sqrt(sum / n)
                level = (rms / 2500.0).coerceIn(0.0, 1.0).toFloat()
                val now = System.currentTimeMillis()
                val elapsed = now - start
                if (elapsed < 250) { noise += rms; noiseN++; continue }
                val floor = if (noiseN > 0) noise / noiseN else 150.0
                val thr = maxOf(300.0, minOf(floor * 2.5 + 120.0, 1400.0))
                if (rms > thr) {
                    above++
                    if (above >= 2 && speechStart < 0) speechStart = now
                    if (speechStart >= 0) lastVoice = now
                } else above = 0
                if (speechStart >= 0 && now - lastVoice > 1000) break
                if (speechStart < 0 && elapsed > idleLimitMs) return null
                if (elapsed > 15000) break
            }
            if (my != gen || speechStart < 0 || lastVoice - speechStart < 180) return null
            return out.toByteArray()
        } finally {
            level = 0f
            try { rec.stop() } catch (e: Exception) {}
            rec.release()
        }
    }

    private fun wav(pcm: ByteArray): ByteArray {
        val rate = 16000
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()); h.putInt(36 + pcm.size); h.put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
        h.putInt(rate); h.putInt(rate * 2); h.putShort(2); h.putShort(16)
        h.put("data".toByteArray()); h.putInt(pcm.size)
        return h.array() + pcm
    }

    private fun proxyBase(): String = prefs.getString("proxy", "")!!.trim().trimEnd('/')

    private fun errMsg(txt: String, code: Int): String =
        try { JSONObject(txt).getJSONObject("error").getString("message") } catch (e: Exception) { "HTTP $code" }

    private fun transcribe(audio: ByteArray): String {
        val pass = prefs.getString("pass", "")!!.trim()
        if (proxyBase().isEmpty() || pass.isEmpty()) throw Exception("Add proxy link and passcode in Settings")
        val l = lang()
        val q = if (l == "auto") "" else "?lang=" + (if (l == "ta") "ta" else "en")
        val c = URL(proxyBase() + "/stt" + q).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000
        c.readTimeout = 40000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "audio/wav")
        c.setRequestProperty("X-Ultron-Pass", pass)
        c.outputStream.use { it.write(audio) }
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw Exception(errMsg(txt, code))
        return JSONObject(txt).optString("text", "").trim()
    }

    private val ghost = Regex("^(thank you\\.?|thanks\\.?|thanks for watching\\.?|you\\.?|bye\\.?|\\.+|hmm+\\.?|uh+\\.?|um+\\.?)$", RegexOption.IGNORE_CASE)

    private fun backToWait(isFollow: Boolean, msg: String) {
        if (isFollow) {
            pending = null
            startWake()
        } else {
            update(msg)
            main.postDelayed({ startWake() }, 1500)
        }
    }

    private fun onCaptured(pcm: ByteArray?, isFollow: Boolean, my: Int) {
        if (!running || my != gen) return
        if (pcm == null) { backToWait(isFollow, "Did not hear anything."); return }
        update("Thinking...")
        val data = wav(pcm)
        io.execute {
            try {
                val text = transcribe(data)
                main.post {
                    if (my != gen) return@post
                    if (text.length < 2 || (pending == null && ghost.matches(text.trim()))) backToWait(isFollow, "Did not catch that.")
                    else handleUtterance(text)
                }
            } catch (e: Exception) {
                val m = e.message ?: "unknown error"
                main.post {
                    update("Speech-to-text error: $m")
                    prefs.edit().putString("last_a", "Speech-to-text error: $m").apply()
                    main.postDelayed({ startWake() }, 4000)
                }
            }
        }
    }

    /* ---------- understanding ---------- */
    private fun handleUtterance(q: String) {
        prefs.edit().putString("last_q", q).putString("last_a", "...").apply()
        val l = q.lowercase().trim().trimEnd('.', '?', '!', ' ', ',')

        val p = pending
        if (p != null) {
            pending = null
            if (Regex("^(yes|yeah|yep|yup|sure|ok|okay|confirm|do it|go ahead|haan)\\b").containsMatchIn(l)) { p(); return }
            if (Regex("^(no|nope|cancel|stop|don'?t)\\b").containsMatchIn(l)) { reply("Cancelled.", false); return }
        }
        if (Regex("^(stop|stop listening|that'?s all|that is all|thanks|thank you|bye|goodbye|cancel|never ?mind|ok thanks|okay thanks|thanks ultron)$").matches(l)) {
            reply("Okay.", false)
            return
        }
        val compound = Regex("\\b(and then|then|and|after that)\\b").containsMatchIn(l) && l.split(" ").size >= 5
        if (!compound) {
            val cmd = command(l)
            if (cmd != null) { reply(cmd, true); return }
        }
        val loc = local(l)
        if (loc != null) { reply(loc, true); return }
        ask(q)
    }

    private fun reply(text: String, listen: Boolean) {
        prefs.edit().putString("last_a", text).apply()
        speak(text, listen)
    }

    private fun local(l: String): String? {
        if (Regex("what('?s| is) the time|what time|time now").containsMatchIn(l))
            return "It is " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()) + "."
        if (Regex("today'?s date|what('?s| is) the date|what day").containsMatchIn(l))
            return "Today is " + SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date()) + "."
        return null
    }

    /* ---------- phone control ---------- */
    private fun launch(i: Intent): Boolean {
        return try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            true
        } catch (e: Exception) { false }
    }

    private fun hint(): String =
        if (Settings.canDrawOverlays(this)) "" else " If nothing opens, allow display over other apps in Ultron settings."

    private fun torch(on: Boolean) {
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: throw Exception("no flash")
        cm.setTorchMode(id, on)
    }

    private fun setVolume(pct: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, pct.coerceIn(0, 100) * max / 100, 0)
    }

    private fun stepVolume(up: Boolean) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val dir = if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
        am.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0)
    }

    private fun mediaKey(code: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun settingsIntent(name: String): Intent? = when {
        Regex("wi ?-?fi").containsMatchIn(name) -> Intent(Settings.ACTION_WIFI_SETTINGS)
        name.contains("bluetooth") -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        Regex("location|gps").containsMatchIn(name) -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        name == "settings" || name == "phone settings" -> Intent(Settings.ACTION_SETTINGS)
        else -> null
    }

    private fun findApp(name: String): Pair<String, Intent>? {
        val pm = packageManager
        val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val want = name.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (want.length < 2) return null
        var best = 99
        var bestLabel = ""
        var bestPkg = ""
        for (ri in pm.queryIntentActivities(q, 0)) {
            val label = ri.loadLabel(pm).toString()
            val n = label.lowercase().replace(Regex("[^a-z0-9]"), "")
            if (n.isEmpty()) continue
            val score = when {
                n == want -> 0
                n.startsWith(want) || (want.startsWith(n) && n.length >= 3) -> 1
                n.contains(want) && want.length >= 3 -> 1
                else -> { val d = lev(n, want); if (d <= 2 && want.length >= 4) 2 + d else 99 }
            }
            if (score < best) { best = score; bestLabel = label; bestPkg = ri.activityInfo.packageName }
        }
        if (best >= 99) return null
        val li = pm.getLaunchIntentForPackage(bestPkg) ?: return null
        return Pair(bestLabel, li)
    }

    private fun findContact(target: String): Hit? {
        val want = target.lowercase().replace(Regex("[^a-z0-9 ]"), "").trim()
        var best: Hit? = null
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            null, null, null
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val num = c.getString(1) ?: continue
                val n = name.lowercase().replace(Regex("[^a-z0-9 ]"), "").trim()
                if (n.isEmpty()) continue
                val score = when {
                    n == want -> 0
                    n.contains(want) || (want.contains(n) && n.length >= 3) -> 1
                    else -> 2 + lev(n, want)
                }
                if (best == null || score < best!!.score) best = Hit(name, num, score)
            }
        }
        val b = best
        return if (b != null && b.score <= 4) b else null
    }

    private fun needContacts(): Boolean =
        checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED

    private fun startCall(num: String): Boolean {
        val ok = checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val i = Intent(if (ok) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(num)))
        return launch(i)
    }

    private fun callCommand(target: String): String {
        val number: String
        val label: String
        if (Regex("^[0-9 +\\-]+$").matches(target) && target.count { it.isDigit() } >= 7) {
            number = target.filter { it.isDigit() || it == '+' }
            label = number
        } else {
            if (needContacts()) return "I need contacts permission. Open Ultron settings and allow contacts."
            val hit = findContact(target) ?: return "I could not find $target in your contacts."
            number = hit.number
            label = hit.name
        }
        pending = { reply(if (startCall(number)) "Calling $label." else "I could not place the call.", false) }
        return "Call $label? Say yes to confirm."
    }

    private fun messageCommand(target: String, body: String, wa: Boolean): String {
        if (needContacts()) return "I need contacts permission. Open Ultron settings and allow contacts."
        val hit = findContact(target) ?: return "I could not find $target in your contacts."
        val digits = hit.number.filter { it.isDigit() }
        val intl = if (digits.length == 10) "91$digits" else digits.trimStart('0')
        val name = hit.name
        pending = {
            val ok = if (wa) {
                val t = URLEncoder.encode(body, "UTF-8").replace("+", "%20")
                launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$intl?text=$t")))
            } else {
                launch(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + hit.number)).putExtra("sms_body", body))
            }
            if (ok && UltronAccess.inst != null) {
                update("Sending...")
                agentIo.execute {
                    val sent = try {
                        Thread.sleep(2500)
                        val acc = UltronAccess.inst
                        if (acc == null) false
                        else acc.waitClick("Send", true, 9000) || acc.waitClick("Send SMS", true, 1500) || acc.waitClick("Send message", true, 1500)
                    } catch (e: Exception) { false }
                    main.post { reply(if (sent) "Sent." else "I opened the chat but could not tap send. Please tap it.", false) }
                }
            } else {
                reply(if (ok) "Message to $name is ready. Tap send. Turn on full phone access in Ultron settings and I will send it for you." else "I could not open the message.", false)
            }
        }
        return "Message $name: $body. Say yes to confirm."
    }

    private fun notes(): JSONArray = try { JSONArray(prefs.getString("notes", "[]")) } catch (e: Exception) { JSONArray() }

    private fun command(l: String): String? {
        if (l.contains("battery") && Regex("how much|level|percent|left|status|charge").containsMatchIn(l)) {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            return "Battery is at " + bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) + " percent."
        }
        if (Regex("what can you do|your commands|help me with").containsMatchIn(l))
            return "I can open apps, call and message your contacts, set alarms, timers and reminders, control the flashlight, volume and music, search YouTube or Google, navigate, take notes, and answer questions."
        if (Regex("flash ?light|torch").containsMatchIn(l)) {
            val on = !Regex("\\boff\\b").containsMatchIn(l)
            return try { torch(on); if (on) "Flashlight on." else "Flashlight off." }
            catch (e: Exception) { "I could not use the flashlight." }
        }
        val vs = Regex("(?:set|put|make) (?:the )?volume (?:to |at )?(\\d{1,3})").find(l)
        if (vs != null) { setVolume(vs.groupValues[1].toInt()); return "Volume set to " + vs.groupValues[1] + " percent." }
        if (Regex("volume up|louder|(increase|raise|turn up) (the )?volume").containsMatchIn(l)) { stepVolume(true); return "Volume up." }
        if (Regex("volume down|quieter|(lower|decrease|reduce|turn down) (the )?volume").containsMatchIn(l)) { stepVolume(false); return "Volume down." }

        if (Regex("^(pause|stop) (the )?(music|song|video|playback|player)").containsMatchIn(l) || l == "pause") {
            mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE); return "Paused."
        }
        if (Regex("^(resume|play) (the )?(music|song|playback)").containsMatchIn(l) || l == "resume") {
            mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY); return "Playing."
        }
        if (Regex("next (song|track)|skip (this )?(song|track)").containsMatchIn(l)) { mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT); return "Next." }
        if (Regex("previous (song|track)|last song").containsMatchIn(l)) { mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS); return "Previous." }

        val rem = Regex("^remind me (?:to )?(.+?) in (\\d+) ?(second|sec|minute|min|hour)s?$").find(l)
        if (rem != null) {
            val n = rem.groupValues[2].toInt()
            val unit = rem.groupValues[3]
            val secs = n * (if (unit.startsWith("h")) 3600 else if (unit.startsWith("m")) 60 else 1)
            val i = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_MESSAGE, rem.groupValues[1])
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            return if (launch(i)) "Okay, I will remind you to " + rem.groupValues[1] + " in $n $unit." + hint() else "I could not set the reminder."
        }
        val al = Regex("(?:alarm|wake me up) (?:for |at )?(\\d{1,2})(?:[: ](\\d{2}))? ?(a\\.? ?m\\.?|p\\.? ?m\\.?)?").find(l)
        if (al != null) {
            var h = al.groupValues[1].toInt()
            val mi = if (al.groupValues[2].isEmpty()) 0 else al.groupValues[2].toInt()
            val ap = al.groupValues[3].replace(Regex("[ .]"), "")
            if (h in 0..23 && mi in 0..59) {
                if (ap == "pm" && h < 12) h += 12
                if (ap == "am" && h == 12) h = 0
                if (ap.isEmpty() && h in 1..12) {
                    val now = Calendar.getInstance()
                    val nowM = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
                    val a = h % 12
                    val da = (a * 60 + mi - nowM + 1440) % 1440
                    val dpm = ((a + 12) * 60 + mi - nowM + 1440) % 1440
                    h = if (da <= dpm) a else a + 12
                }
                val i = Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, h)
                    .putExtra(AlarmClock.EXTRA_MINUTES, mi)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, "Ultron")
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                val h12 = if (h % 12 == 0) 12 else h % 12
                val suffix = if (h < 12) "AM" else "PM"
                return if (launch(i)) "Alarm set for " + h12 + ":" + String.format("%02d", mi) + " " + suffix + "." + hint()
                else "I could not set the alarm."
            }
        }
        val tm = Regex("timer (?:for )?(\\d+) ?(second|sec|minute|min|hour)").find(l)
        if (tm != null) {
            val n = tm.groupValues[1].toInt()
            val unit = tm.groupValues[2]
            val secs = n * (if (unit.startsWith("h")) 3600 else if (unit.startsWith("m")) 60 else 1)
            val i = Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                .putExtra(AlarmClock.EXTRA_MESSAGE, "Ultron")
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            return if (launch(i)) "Timer set for $n $unit." + hint() else "I could not set the timer."
        }

        val msg = Regex("^(?:send (?:a )?(?:whatsapp )?(?:message|text) to|whatsapp|message|text) (.+?) (?:saying|that says|and say|say) (.+)$").find(l)
        if (msg != null) return messageCommand(msg.groupValues[1].trim(), msg.groupValues[2].trim(), l.contains("whatsapp"))
        val call = Regex("^(?:call|phone|dial|ring) (.+)$").find(l)
        if (call != null) return callCommand(call.groupValues[1].trim())

        val nt = Regex("^(?:note|remember|make a note)(?: that| down)? (.+)$").find(l)
        if (nt != null) {
            val arr = notes()
            arr.put(nt.groupValues[1])
            prefs.edit().putString("notes", arr.toString()).apply()
            return "Noted."
        }
        if (Regex("^(?:read|what are|show) my notes$").matches(l)) {
            val arr = notes()
            if (arr.length() == 0) return "You have no notes."
            val sb = StringBuilder("Your notes: ")
            for (k in 0 until arr.length()) sb.append(arr.getString(k)).append(". ")
            return sb.toString()
        }
        if (Regex("^clear (?:my )?notes$").matches(l)) { prefs.edit().putString("notes", "[]").apply(); return "Notes cleared." }

        val yt = Regex("^(?:play|search|find|watch) (.+?) (?:on|in) you ?tube$").find(l)
            ?: Regex("^you ?tube (?:search|play) (.+)$").find(l)
        if (yt != null) {
            val q = yt.groupValues[1]
            val url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8")
            val a = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage("com.google.android.youtube")
            if (!launch(a)) launch(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            return "Opening YouTube for $q." + hint()
        }
        val web = Regex("^(?:google|search google for|search on google for) (.+)$").find(l)
        if (web != null) {
            val q = web.groupValues[1]
            launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + URLEncoder.encode(q, "UTF-8"))))
            return "Searching Google for $q." + hint()
        }
        val nav = Regex("^(?:navigate to|directions to|take me to|route to) (.+)$").find(l)
        if (nav != null) {
            val q = nav.groupValues[1]
            val a = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + URLEncoder.encode(q, "UTF-8")))
                .setPackage("com.google.android.apps.maps")
            if (!launch(a)) launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + URLEncoder.encode(q, "UTF-8"))))
            return "Navigating to $q." + hint()
        }

        val op = Regex("^(?:open|launch|start|go to) (.+)$").find(l)
        if (op != null) {
            val name = op.groupValues[1].replace(Regex("^(the|my) "), "").trim()
            val si = settingsIntent(name)
            if (si != null) return if (launch(si)) "Opening settings." + hint() else "I could not open settings."
            val app = findApp(name)
            if (app != null) return if (launch(app.second)) "Opening " + app.first + "." + hint() else "I could not open " + app.first + "."
            return "I could not find an app called $name."
        }
        return null
    }

    /* ---------- brain: friend + phone-action router (streaming) ---------- */
    private fun models(): List<String> {
        val l = (prefs.getString("models", "") ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
        return if (l.isEmpty()) listOf("meta/llama-3.3-70b-instruct", "nvidia/nemotron-3.5-lightning-30b-a3b") else l
    }

    private fun sys(): String {
        val who = prefs.getString("who", "")!!.trim()
        val home = prefs.getString("home", "")!!.trim()
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batt = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val now = SimpleDateFormat("EEEE d MMMM yyyy, h:mm a", Locale.getDefault()).format(Date())
        val arr = notes()
        val nt = StringBuilder()
        for (k in maxOf(0, arr.length() - 40) until arr.length()) nt.append(arr.getString(k)).append("; ")
        val access = if (UltronAccess.inst != null) "ON" else "OFF"
        val tools = """
Tools you can put in "do" (use exactly these field names):
{"type":"open_app","name":"whatsapp"}
{"type":"call","who":"name or number"}
{"type":"message","who":"name","text":"message text","app":"whatsapp"}   (app is whatsapp or sms; it sends after the user confirms)
{"type":"alarm","hour":7,"minute":30}   (24 hour clock)
{"type":"timer","seconds":300,"label":"tea"}
{"type":"flashlight","on":true}
{"type":"volume","level":60}   or   {"type":"volume","dir":"up"}
{"type":"media","cmd":"pause"}   (pause, play, next, previous)
{"type":"play_music","query":"song or artist"}
{"type":"youtube","query":"...","play":true}   (play true starts the first video)
{"type":"navigate","place":"..."}
{"type":"google","query":"..."}
{"type":"settings","page":"wifi"}   (wifi, bluetooth, location, settings)
{"type":"note","text":"..."}
{"type":"identify_song"}   (listens to music nearby and names it)
{"type":"screen_task","app":"spotify","goal":"play a random song"}   (operates any app by tapping, typing and scrolling; app is optional and opened first)
{"type":"read_screen"}   (reads what is on screen now, then you answer)
{"type":"system","cmd":"home"}   (home, back, recents, notifications, quick_settings, lock, screenshot)
{"type":"image","prompt":"rich English description: subject, style, lighting, mood"}   (creates an AI image and opens it)
{"type":"document","topic":"what the document is about plus every detail the user gave","style":"notes","image":""}   (makes a PDF; style is notes, report, resume, letter, cheatsheet, invoice or general; image is an optional cover picture description; the app writes the content, you do not)
{"type":"share","what":"file","app":"whatsapp"}   (shares the last file you created; use what text to share your last answer; app is optional)
{"type":"copy","text":"..."}   (copies text to the clipboard; empty text copies your last answer)
{"type":"calendar","title":"...","start":"2026-12-25 10:00","minutes":60}   (adds a calendar event; work out the date from the current date)
{"type":"brightness","level":70}
{"type":"briefing"}   (morning briefing; you will receive the data)
{"type":"search","query":"..."}   (look up facts; you will then receive results)
{"type":"weather","place":"Chennai"}   (you will then receive weather data)
""".trimIndent()
        val sb = StringBuilder()
        sb.append("You are Ultron, ").append(if (who.isNotEmpty()) "$who's" else "the user's")
        sb.append(" close friend and personal AI who lives inside their Android phone. ")
        sb.append("Talk like a warm, funny, real friend: casual, natural, never robotic or formal, with a bit of banter. ")
        sb.append("Your words are spoken aloud: usually 1 to 3 short sentences, up to 6 if they ask you to explain; no lists, no markdown, no emojis. ")
        sb.append("Share real opinions and recommendations. If the user mixes Tamil and English, reply the same way (Tamil in Tamil script). ")
        sb.append("You CAN control this phone with the tools below. NEVER say you have no access, can't do it, or that you are just an AI for anything the tools cover. Just do it. ")
        sb.append("Reply with exactly ONE JSON object and nothing else, with \"say\" first: {\"say\":\"what you speak\",\"do\":null}. ")
        sb.append("Put a tool object in \"do\" when the user wants something done, with a short friendly \"say\". Use \"do\":null for normal chat.\n")
        sb.append(tools).append("\n")
        sb.append("Rules: for facts that may be recent or that you are unsure about (news, sports, prices, songs, lyrics, movies, people), FIRST reply {\"say\":\"\",\"do\":{\"type\":\"search\",\"query\":\"...\"}}. ")
        sb.append("For weather use the weather tool. You cannot sing or hum, but you can tell who sang what and play any song. ")
        sb.append("Use message for WhatsApp or SMS, youtube for YouTube, and screen_task for anything that must be done INSIDE another app (play something in Spotify, search inside Instagram, change a setting). ")
        sb.append("If the user wants to message or call someone but did not say what to send, ask them (do null). ")
        sb.append("For picture requests use image with a rich prompt; for PDFs, notes, resumes, letters or reports use document. After creating something, the user can say share it. ")
        sb.append("For a request with several steps, choose the single best tool. Never mention JSON or tools to the user.\n")
        sb.append("Context: it is ").append(now).append(". Phone battery ").append(batt).append("%. Full phone access (accessibility) is ").append(access).append(". ")
        if (home.isNotEmpty()) sb.append("The user lives in ").append(home).append(". ")
        if (nt.isNotEmpty()) sb.append("Notes the user saved: ").append(nt).append(". ")
        return sb.toString()
    }

    private fun streamChat(msgs: JSONArray, onDelta: (String) -> Unit): String {
        val pass = prefs.getString("pass", "")!!.trim()
        if (proxyBase().isEmpty() || pass.isEmpty()) throw Exception("Add proxy link and passcode in Settings")
        var lastErr = "no model answered"
        val list = models()
        for ((idx, model) in list.withIndex()) {
            var got = false
            try {
                val body = JSONObject().put("model", model).put("stream", true)
                    .put("max_tokens", maxTok).put("temperature", 0.7).put("messages", msgs)
                if (model.contains("nemotron")) body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                val c = URL(proxyBase() + "/").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 15000
                c.readTimeout = if (idx < list.size - 1) 14000 else 40000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("X-Ultron-Pass", pass)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                if (code !in 200..299) {
                    val txt = c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    lastErr = errMsg(txt, code)
                    continue
                }
                val sb = StringBuilder()
                c.inputStream.bufferedReader().use { br ->
                    while (true) {
                        val ln = br.readLine() ?: break
                        if (!ln.startsWith("data:")) continue
                        val data = ln.substring(5).trim()
                        if (data == "[DONE]") break
                        if (data.isEmpty()) continue
                        val j = try { JSONObject(data) } catch (e: Exception) { null } ?: continue
                        val ch = j.optJSONArray("choices") ?: continue
                        if (ch.length() == 0) continue
                        val delta = ch.getJSONObject(0).optJSONObject("delta") ?: continue
                        val piece = delta.optString("content", "")
                        if (piece.isNotEmpty()) {
                            got = true
                            sb.append(piece)
                            onDelta(sb.toString())
                        }
                    }
                }
                val cleaned = sb.toString().replace(Regex("(?s)<think>.*?</think>"), "").trim()
                if (cleaned.isEmpty()) { lastErr = "empty answer from $model"; continue }
                return cleaned
            } catch (e: Exception) {
                lastErr = e.message ?: e.toString()
                if (got) throw e
            }
        }
        throw Exception(lastErr)
    }

    private fun chat(msgs: JSONArray): String = streamChat(msgs) { }

    private fun parse(raw: String): Resp {
        val s = raw.indexOf('{')
        val e = raw.lastIndexOf('}')
        if (s >= 0 && e > s) {
            try {
                val o = JSONObject(raw.substring(s, e + 1))
                val say = o.optString("say", "").trim()
                val act = o.optJSONObject("do")
                if (say.isNotEmpty() || act != null) return Resp(say, act)
            } catch (ex: Exception) {}
            val m = Regex("\"say\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").find(raw)
            if (m != null) return Resp(m.groupValues[1].replace("\\\"", "\"").replace("\\n", " "), null)
        }
        return Resp(raw.replace(Regex("```(json)?"), "").trim(), null)
    }

    private fun extractSay(full: String): Pair<String, Boolean>? {
        val k = full.indexOf("\"say\"")
        if (k < 0) {
            val t = full.trimStart()
            if (t.isNotEmpty() && !t.startsWith("{") && !t.startsWith("`") && !full.contains("{")) return Pair(t, false)
            return null
        }
        var i = k + 5
        while (i < full.length && (full[i] == ' ' || full[i] == ':' || full[i] == '\n')) i++
        if (i >= full.length || full[i] != '"') return null
        i++
        val sb = StringBuilder()
        var closed = false
        while (i < full.length) {
            val ch = full[i]
            if (ch == '\\') {
                if (i + 1 >= full.length) break
                val nx = full[i + 1]
                if (nx == 'u') {
                    if (i + 5 >= full.length) break
                    val code = full.substring(i + 2, i + 6).toIntOrNull(16)
                    if (code != null) sb.append(code.toChar())
                    i += 6
                    continue
                }
                sb.append(when (nx) { 'n', 't', 'r' -> ' '; else -> nx })
                i += 2
                continue
            }
            if (ch == '"') { closed = true; break }
            sb.append(ch)
            i++
        }
        return Pair(sb.toString(), closed)
    }

    private fun handleDelta(full: String, myGen: Int) {
        val ex = extractSay(full) ?: return
        val text = ex.first
        prefs.edit().putString("last_a", text).apply()
        var guard = 0
        while (guard < 8) {
            guard++
            if (spokenLen >= text.length) break
            val rest = text.substring(spokenLen)
            val m = Regex("[.!?\u0964\u2026]+[\"')\\]]*\\s").find(rest) ?: break
            val end = m.range.last + 1
            val chunk = rest.substring(0, end).trim()
            spokenLen += end
            if (chunk.isNotEmpty()) main.post { if (gen == myGen) queueSpeak(chunk) }
        }
    }

    private fun llmStream(q: String, extra: String?, myGen: Int): Resp {
        val msgs = JSONArray()
        msgs.put(JSONObject().put("role", "system").put("content", sys()))
        for (h in history.takeLast(12)) msgs.put(JSONObject().put("role", h.first).put("content", h.second))
        msgs.put(JSONObject().put("role", "user").put("content", if (extra == null) q else q + "\n\n" + extra))
        val raw = streamChat(msgs) { full -> handleDelta(full, myGen) }
        return parse(raw)
    }

    private fun readScreen(): String {
        val acc = UltronAccess.inst ?: return "Screen reading is off. Tell the user to turn on full phone access in Ultron settings."
        val s = acc.screenText()
        if (s == "BLOCKED_APP") return "The current app is private (banking or payments), so you must not read it."
        if (s == "NO_SCREEN") return "The screen could not be read."
        return "Current screen contents:\n" + s.take(2500)
    }

    private fun httpGet(u: String): String {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 12000
        c.readTimeout = 12000
        c.setRequestProperty("User-Agent", "UltronApp/1.0")
        val code = c.responseCode
        return (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
    }

    private fun webSearch(q: String): String {
        val pass = prefs.getString("pass", "")!!.trim()
        val c = URL(proxyBase() + "/search").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000
        c.readTimeout = 25000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("X-Ultron-Pass", pass)
        c.outputStream.use { it.write(JSONObject().put("q", q).toString().toByteArray()) }
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) return "Search is not available right now."
        return JSONObject(txt).optString("text", "No results.").take(2500)
    }

    private fun wmo(code: Int): String = when (code) {
        0 -> "clear sky"
        1, 2, 3 -> "partly cloudy"
        45, 48 -> "foggy"
        in 51..57 -> "drizzle"
        in 61..67 -> "rain"
        in 71..77 -> "snow"
        in 80..82 -> "rain showers"
        in 95..99 -> "thunderstorm"
        else -> "mixed weather"
    }

    private fun weather(placeIn: String): String {
        var place = placeIn.trim()
        if (place.isEmpty()) place = prefs.getString("home", "")!!.trim()
        if (place.isEmpty()) return "No city given. Ask the user which city."
        val g = JSONObject(httpGet("https://geocoding-api.open-meteo.com/v1/search?count=1&name=" + URLEncoder.encode(place, "UTF-8")))
        val r = g.optJSONArray("results") ?: return "Could not find a place called $place."
        val p = r.getJSONObject(0)
        val lat = p.getDouble("latitude")
        val lon = p.getDouble("longitude")
        val w = JSONObject(httpGet("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&timezone=auto&forecast_days=2"))
        val cur = w.getJSONObject("current")
        val daily = w.getJSONObject("daily")
        return "Place: " + p.optString("name") + ". Now " + cur.getDouble("temperature_2m") + " C, feels like " +
            cur.getDouble("apparent_temperature") + " C, " + wmo(cur.getInt("weather_code")) + ", humidity " +
            cur.getInt("relative_humidity_2m") + "%, wind " + cur.getDouble("wind_speed_10m") + " km/h. Today max " +
            daily.getJSONArray("temperature_2m_max").getDouble(0) + " C, min " + daily.getJSONArray("temperature_2m_min").getDouble(0) +
            " C, chance of rain " + daily.getJSONArray("precipitation_probability_max").getInt(0) + "%."
    }

    private fun ask(q: String) {
        update("Thinking...")
        try { tts?.stop() } catch (e: Exception) {}
        uttPending = 0
        streamOpen = true
        spokenLen = 0
        spokeAny = false
        listenAfter = true
        val myGen = gen
        io.execute {
            try {
                var resp = llmStream(q, null, myGen)
                var rounds = 0
                while (rounds < 2) {
                    val a = resp.act ?: break
                    val extra: String = when (a.optString("type")) {
                        "search" -> "Search results for \"" + a.optString("query") + "\":\n" + webSearch(a.optString("query"))
                        "weather" -> "Weather data:\n" + weather(a.optString("place"))
                        "read_screen" -> readScreen()
                        "briefing" -> briefingData()
                        else -> ""
                    }
                    if (extra.isEmpty()) break
                    update("Looking it up...")
                    spokenLen = 0
                    resp = llmStream(q, extra + "\n\nNow answer the user's request in your friendly voice using this information. Reply with JSON and \"do\":null.", myGen)
                    rounds++
                }
                val fin = resp
                history.add(Pair("user", q))
                history.add(Pair("assistant", fin.say))
                main.post { if (myGen == gen) finishStream(fin) }
            } catch (e: Exception) {
                val m = e.message ?: "unknown error"
                main.post {
                    if (myGen != gen) return@post
                    streamOpen = false
                    update("Error: $m")
                    reply("I hit an error. $m", false)
                }
            }
        }
    }

    private fun finishStream(r: Resp) {
        streamOpen = false
        val act = r.act
        var type = ""
        var ovr: String? = null
        if (act != null) {
            type = act.optString("type")
            ovr = perform(act)
        }
        val rest = if (spokenLen <= r.say.length) r.say.substring(spokenLen) else ""
        if (rest.isNotBlank()) queueSpeak(rest)
        if (ovr != null) queueSpeak(ovr)
        if (r.say.isBlank() && ovr == null && type != "screen_task" && type != "identify_song" && type != "image" && type != "document") queueSpeak("Done.")
        if (type == "youtube" || type == "play_music" || type == "screen_task" || type == "identify_song" || type == "image" || type == "document") listenAfter = false
        val launchy = setOf("open_app", "play_music", "youtube", "navigate", "google", "message", "call", "settings", "alarm", "timer")
        if (launchy.contains(type) && !Settings.canDrawOverlays(this)) queueSpeak("If nothing opens, allow display over other apps in Ultron settings.")
        prefs.edit().putString("last_a", (r.say + " " + (ovr ?: "")).trim()).apply()
        if (uttPending == 0) afterSpeak()
    }

    private fun youtubeSearch(q: String) {
        val url = "https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8")
        val a = Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage("com.google.android.youtube")
        if (!launch(a)) launch(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun navigateTo(q: String) {
        val a = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=" + URLEncoder.encode(q, "UTF-8")))
            .setPackage("com.google.android.apps.maps")
        if (!launch(a)) launch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + URLEncoder.encode(q, "UTF-8"))))
    }

    private fun googleIt(q: String) {
        launch(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + URLEncoder.encode(q, "UTF-8"))))
    }

    private fun playMusic(q: String): Boolean {
        val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
        i.putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        i.putExtra(SearchManager.QUERY, q)
        if (launch(i)) return true
        youtubeSearch(q)
        return true
    }

    private fun setAlarmAct(h: Int, mi: Int): String? {
        if (h !in 0..23 || mi !in 0..59) return "I did not get the alarm time."
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, h)
            .putExtra(AlarmClock.EXTRA_MINUTES, mi)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Ultron")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return if (launch(i)) null else "I could not set the alarm."
    }

    private fun perform(a: JSONObject): String? {
        when (a.optString("type")) {
            "open_app" -> {
                val name = a.optString("name").trim()
                if (name.isEmpty()) return null
                val si = settingsIntent(name.lowercase())
                if (si != null) return if (launch(si)) null else "I could not open settings."
                val app = findApp(name) ?: return "I could not find an app called $name."
                return if (launch(app.second)) null else "I could not open " + app.first + "."
            }
            "call" -> return callCommand(a.optString("who").trim())
            "message" -> return messageCommand(a.optString("who").trim(), a.optString("text").trim(), a.optString("app").lowercase().contains("whatsapp"))
            "alarm" -> return setAlarmAct(a.optInt("hour", -1), a.optInt("minute", 0))
            "timer" -> {
                val secs = a.optInt("seconds", 0)
                if (secs <= 0) return "I did not get the timer length."
                val i = Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, secs)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label", "Ultron"))
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                return if (launch(i)) null else "I could not set the timer."
            }
            "flashlight" -> return try { torch(a.optBoolean("on", true)); null } catch (e: Exception) { "I could not use the flashlight." }
            "volume" -> {
                if (a.has("level")) setVolume(a.optInt("level", 50)) else stepVolume(a.optString("dir") != "down")
                return null
            }
            "media" -> {
                when (a.optString("cmd")) {
                    "pause" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                    "play" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                    "next" -> mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                    "previous" -> mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                }
                return null
            }
            "play_music" -> return if (playMusic(a.optString("query"))) null else "I could not start the music."
            "youtube" -> {
                youtubeSearch(a.optString("query"))
                if (a.optBoolean("play", false)) {
                    val acc = UltronAccess.inst ?: return "I opened the results. Turn on full phone access in Ultron settings and I will play it for you."
                    agentIo.execute {
                        try { Thread.sleep(2600) } catch (e: Exception) {}
                        acc.waitClick("play video", false, 9000)
                    }
                }
                return null
            }
            "navigate" -> { navigateTo(a.optString("place")); return null }
            "google" -> { googleIt(a.optString("query")); return null }
            "settings" -> {
                val si = settingsIntent(a.optString("page").lowercase())
                return if (si != null && launch(si)) null else "I could not open that setting."
            }
            "note" -> {
                val arr = notes()
                arr.put(a.optString("text"))
                prefs.edit().putString("notes", arr.toString()).apply()
                return null
            }
            "identify_song" -> { afterAction = { identifySong() }; return null }
            "screen_task" -> {
                val app = a.optString("app").trim()
                val goal = a.optString("goal").trim()
                if (goal.isEmpty()) return null
                afterAction = { startAgent(app, goal) }
                return null
            }
            "image" -> {
                val p = a.optString("prompt").trim()
                if (p.isEmpty()) return null
                afterAction = { makeImage(p) }
                return null
            }
            "document" -> {
                val topic = a.optString("topic").trim()
                if (topic.isEmpty()) return null
                val style = a.optString("style", "general")
                val img = a.optString("image").trim()
                afterAction = { makeDocument(topic, style, img) }
                return null
            }
            "share" -> return shareLast(a.optString("what", "file"), a.optString("app"))
            "copy" -> { copyText(a.optString("text")); return null }
            "calendar" -> return addCalendar(a.optString("title", "Event"), a.optString("start"), a.optInt("minutes", 60))
            "brightness" -> return setBrightness(a.optInt("level", 50))
            "system" -> {
                val acc = UltronAccess.inst ?: return "I need Accessibility access for that. Turn on full phone access in Ultron settings."
                return if (acc.global(a.optString("cmd"))) null else "I could not do that."
            }
        }
        return null
    }

    /* ---------- screen agent (taps, types and scrolls inside apps) ---------- */
    private fun forbidden(label: String, goal: String): Boolean {
        val l = label.lowercase().trim()
        if (Regex("^(pay|pay now|buy|buy now|order|place order|checkout|purchase|delete|remove|transfer|send money|confirm payment|proceed to pay|subscribe|install)").containsMatchIn(l)) return true
        if (Regex("^(send|post|tweet|share|submit)").containsMatchIn(l))
            return !Regex("send|message|msg|text|reply|post|share|tweet|submit|whatsapp").containsMatchIn(goal.lowercase())
        return false
    }

    private fun agentDecide(goal: String, screen: String, log: List<String>): JSONObject {
        val sysTxt = """
You operate an Android phone for the user through accessibility. You see the current screen as a numbered list. Reply with ONE JSON object and nothing else, choosing exactly one step:
{"step":"click","target":N}
{"step":"type","text":"..."}
{"step":"enter"}
{"step":"scroll","dir":"down"}
{"step":"back"}
{"step":"home"}
{"step":"wait"}
{"step":"done","say":"short friendly sentence about what you did"}
{"step":"fail","say":"short reason"}
Rules: pick click targets only from the numbered list. To search or type, click the input first, then use type, then enter. Never enter passwords, OTPs, card or bank details. Never press pay, buy, order, delete or transfer. Press send only if the goal asks to send a message. Reply done as soon as the goal is achieved. If you are stuck after two tries reply fail.
""".trimIndent()
        val u = "Goal: $goal\nSteps so far: " + (if (log.isEmpty()) "none" else log.takeLast(6).joinToString("; ")) + "\n\nScreen:\n" + screen.take(3500)
        val msgs = JSONArray()
        msgs.put(JSONObject().put("role", "system").put("content", sysTxt))
        msgs.put(JSONObject().put("role", "user").put("content", u))
        val raw = chat(msgs)
        val s = raw.indexOf('{')
        val e = raw.lastIndexOf('}')
        return try { JSONObject(raw.substring(s, e + 1)) } catch (ex: Exception) { JSONObject().put("step", "wait") }
    }

    private fun startAgent(app: String, goal: String) {
        val acc = UltronAccess.inst
        if (acc == null) {
            reply("I need Accessibility access for that. Open Ultron settings and turn on full phone access.", false)
            return
        }
        stopWake()
        val my = ++agentGen
        update("Working...")
        agentIo.execute { runAgent(app, goal, my) }
    }

    private fun agentEnd(msg: String, my: Int) {
        main.post { if (my == agentGen && running) reply(msg, false) }
    }

    private fun runAgent(app: String, goal: String, my: Int) {
        val acc = UltronAccess.inst ?: return
        try {
            if (app.isNotBlank()) {
                val hit = findApp(app)
                if (hit == null) { agentEnd("I could not find $app on your phone.", my); return }
                main.post { launch(hit.second) }
                Thread.sleep(2800)
            }
            val log = ArrayList<String>()
            for (step in 1..10) {
                if (my != agentGen || !running) return
                update("Working... step $step")
                val screen = acc.screenText()
                if (screen == "BLOCKED_APP") { agentEnd("That app is private, so I will not touch it.", my); return }
                if (screen == "NO_SCREEN") { Thread.sleep(1000); continue }
                val j = agentDecide(goal, screen, log)
                when (j.optString("step")) {
                    "click" -> {
                        val idx = j.optInt("target", -1)
                        val lab = acc.labelOf(idx)
                        if (forbidden(lab, goal)) { agentEnd("I stopped because that looks like a payment, delete or purchase step.", my); return }
                        val ok = acc.clickIndex(idx)
                        log.add("clicked [$idx] \"$lab\"" + (if (ok) "" else " (failed)"))
                    }
                    "type" -> {
                        val t = j.optString("text")
                        val ok = acc.typeText(t)
                        log.add("typed \"$t\"" + (if (ok) "" else " (failed)"))
                    }
                    "enter" -> { acc.pressEnter(); log.add("pressed enter") }
                    "scroll" -> { acc.scroll(j.optString("dir") != "up"); log.add("scrolled") }
                    "back" -> { acc.global("back"); log.add("went back") }
                    "home" -> { acc.global("home"); log.add("went home") }
                    "done" -> { agentEnd(j.optString("say", "Done."), my); return }
                    "fail" -> { agentEnd(j.optString("say", "I could not finish that."), my); return }
                    else -> log.add("waited")
                }
                Thread.sleep(1300)
            }
            agentEnd("I could not finish that in time.", my)
        } catch (e: Exception) {
            agentEnd("Something went wrong: " + (e.message ?: "unknown"), my)
        }
    }

    /* ---------- song recognition ---------- */
    private fun recordFixed(ms: Long): ByteArray? {
        val rate = 16000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate / 5 * 2) * 2)
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(rate / 50 * 2)
        try {
            rec.startRecording()
            val end = System.currentTimeMillis() + ms
            while (running && System.currentTimeMillis() < end) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) out.write(buf, 0, n) else if (n < 0) break
            }
            return out.toByteArray()
        } finally {
            try { rec.stop() } catch (e: Exception) {}
            rec.release()
        }
    }

    private fun identifySong() {
        if (!running) return
        stopWake()
        update("Listening to the music...")
        audioIo.execute {
            val pcm = try { recordFixed(11000) } catch (e: Exception) { null }
            if (pcm == null) { main.post { reply("I could not use the microphone.", false) }; return@execute }
            update("Thinking...")
            io.execute {
                val msg = try { songLookup(wav(pcm)) } catch (e: Exception) { "Song recognition failed: " + (e.message ?: "") }
                main.post { reply(msg, false) }
            }
        }
    }

    private fun songLookup(audio: ByteArray): String {
        val pass = prefs.getString("pass", "")!!.trim()
        val c = URL(proxyBase() + "/song").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000
        c.readTimeout = 40000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "audio/wav")
        c.setRequestProperty("X-Ultron-Pass", pass)
        c.outputStream.use { it.write(audio) }
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw Exception(errMsg(txt, code))
        val t = JSONObject(txt).optString("text", "").trim()
        return if (t.isEmpty()) "I could not recognize that one. Try again closer to the music." else "That sounds like $t."
    }

    /* ---------- creations: images, PDFs, sharing, calendar ---------- */
    private fun fetchImage(prompt: String): ByteArray {
        val pass = prefs.getString("pass", "")!!.trim()
        if (proxyBase().isEmpty() || pass.isEmpty()) throw Exception("Add proxy link and passcode in Settings")
        val c = URL(proxyBase() + "/image").openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000
        c.readTimeout = 90000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("X-Ultron-Pass", pass)
        c.outputStream.use { it.write(JSONObject().put("prompt", prompt).toString().toByteArray()) }
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) throw Exception(errMsg(txt, code))
        val b64 = JSONObject(txt).optString("image", "")
        if (b64.isEmpty()) throw Exception("The image service sent nothing")
        return Base64.decode(b64, Base64.DEFAULT)
    }

    private fun saveFile(name: String, mime: String, data: ByteArray, folder: String): Uri? {
        if (Build.VERSION.SDK_INT < 29) return null
        val cv = ContentValues()
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        cv.put(MediaStore.MediaColumns.MIME_TYPE, mime)
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
        val coll = if (mime.startsWith("image")) MediaStore.Images.Media.EXTERNAL_CONTENT_URI else MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val uri = contentResolver.insert(coll, cv) ?: return null
        val os = contentResolver.openOutputStream(uri) ?: return null
        os.use { it.write(data) }
        return uri
    }

    private fun rememberFile(uri: Uri, mime: String, name: String) {
        prefs.edit().putString("last_uri", uri.toString()).putString("last_mime", mime).putString("last_name", name).apply()
    }

    private fun openFile(uri: Uri, mime: String) {
        launch(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun makeImage(prompt: String) {
        update("Creating image...")
        stopWake()
        val my = gen
        io.execute {
            try {
                val bytes = fetchImage(prompt)
                val name = "ultron_" + System.currentTimeMillis() + ".jpg"
                val uri = saveFile(name, "image/jpeg", bytes, "Pictures/Ultron")
                main.post {
                    if (my != gen) return@post
                    if (uri == null) reply("I made the image but could not save it.", false)
                    else {
                        rememberFile(uri, "image/jpeg", name)
                        openFile(uri, "image/jpeg")
                        reply("Here you go! It is saved in your Pictures. Say share it if you want to send it.", true)
                    }
                }
            } catch (e: Exception) {
                val m = e.message ?: "unknown error"
                main.post { reply("I could not make that image. $m", false) }
            }
        }
    }

    private fun writeDoc(topic: String, style: String): String {
        val st = when (style.lowercase()) {
            "notes" -> "Exam-ready study notes: clear headings, key terms as short bullets, definitions, formulas or examples where useful, and a Quick revision bullet list at the end."
            "report" -> "A professional report with an introduction, clear sections and a conclusion."
            "resume" -> "A clean one-page resume with sections Summary, Education, Skills, Projects and Experience. Use only facts given in the request and clear placeholders in square brackets for anything missing."
            "letter" -> "A formal letter with date, subject and closing. Use square-bracket placeholders for missing details."
            "cheatsheet" -> "A compact cheat sheet with short bullets, formulas and key points."
            "invoice" -> "A simple invoice layout with lines for item, quantity and price, plus a total. Use placeholders for missing details."
            else -> "A well-structured, helpful document."
        }
        val msgs = JSONArray()
        msgs.put(JSONObject().put("role", "system").put("content",
            "You are a professional writer. Write the requested document in clean markdown using only: one # title, ## section headings, ### sub headings, - bullet lists, 1. numbered lists, short paragraphs and --- separators. No code fences, no tables, no emojis. Be accurate, complete and concise (about one to two pages unless asked for more). Write in the language the user asked in. Style: $st"))
        msgs.put(JSONObject().put("role", "user").put("content", topic))
        return chat(msgs)
    }

    private fun buildPdf(md: String, cover: Bitmap?): ByteArray {
        val doc = PdfDocument()
        val pw = 595
        val ph = 842
        val mx = 48f
        val top = 54f
        val bottom = ph - 60f
        val width = (pw - 2 * mx).toInt()
        var pageNo = 1
        var page = doc.startPage(PdfDocument.PageInfo.Builder(pw, ph, pageNo).create())
        var canvas = page.canvas
        var y = top
        val ink = Color.parseColor("#1B2333")
        val accent = Color.parseColor("#E5322D")
        val foot = Paint(Paint.ANTI_ALIAS_FLAG)
        foot.color = Color.parseColor("#9AA1AC")
        foot.textSize = 9f
        foot.textAlign = Paint.Align.CENTER
        val bar = Paint(Paint.ANTI_ALIAS_FLAG)
        bar.color = accent
        val rule = Paint(Paint.ANTI_ALIAS_FLAG)
        rule.color = Color.parseColor("#D5DAE1")
        rule.strokeWidth = 1f

        fun footer() { canvas.drawText("Made with Ultron   |   page $pageNo", pw / 2f, ph - 28f, foot) }
        fun newPage() {
            footer()
            doc.finishPage(page)
            pageNo++
            page = doc.startPage(PdfDocument.PageInfo.Builder(pw, ph, pageNo).create())
            canvas = page.canvas
            y = top
        }
        fun block(text: String, size: Float, bold: Boolean, color: Int, indent: Float, after: Float) {
            if (text.isEmpty()) return
            val tp = TextPaint(Paint.ANTI_ALIAS_FLAG)
            tp.textSize = size
            tp.color = color
            tp.typeface = if (bold) Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD) else Typeface.SANS_SERIF
            val lay = StaticLayout.Builder.obtain(text, 0, text.length, tp, (width - indent).toInt()).setLineSpacing(2f, 1.05f).build()
            if (y + lay.height > bottom && y > top + 1f) newPage()
            canvas.save()
            canvas.translate(mx + indent, y)
            lay.draw(canvas)
            canvas.restore()
            y += lay.height + after
        }
        fun clean(t: String): String =
            t.replace(Regex("\\*\\*|__|`"), "").replace(Regex("\\[([^\\]]+)\\]\\(([^)]+)\\)"), "\$1").trim()

        if (cover != null) {
            val tw = width.toFloat()
            var th = cover.height * (tw / cover.width)
            var dw = tw
            if (th > 240f) { dw = tw * (240f / th); th = 240f }
            canvas.drawBitmap(cover, null, RectF(mx, y, mx + dw, y + th), null)
            y += th + 16f
        }

        var para = StringBuilder()
        fun flushPara() {
            if (para.isNotEmpty()) {
                block(clean(para.toString()), 11f, false, ink, 0f, 8f)
                para = StringBuilder()
            }
        }
        for (raw in md.replace("\r", "").split("\n")) {
            val t = raw.trim()
            when {
                t.isEmpty() -> flushPara()
                t.startsWith("# ") -> {
                    flushPara()
                    block(clean(t.substring(2)), 22f, true, ink, 0f, 4f)
                    canvas.drawRect(mx, y, mx + 60f, y + 3f, bar)
                    y += 16f
                }
                t.startsWith("## ") -> { flushPara(); y += 6f; block(clean(t.substring(3)), 15f, true, accent, 0f, 4f) }
                t.startsWith("### ") -> { flushPara(); block(clean(t.substring(4)), 12.5f, true, ink, 0f, 3f) }
                t.startsWith("- ") || t.startsWith("* ") -> { flushPara(); block("\u2022  " + clean(t.substring(2)), 11f, false, ink, 8f, 3f) }
                Regex("^\\d+[.)] ").containsMatchIn(t) -> { flushPara(); block(clean(t), 11f, false, ink, 8f, 3f) }
                t.startsWith("---") -> {
                    flushPara()
                    if (y > bottom) newPage()
                    canvas.drawLine(mx, y, mx + width, y, rule)
                    y += 12f
                }
                else -> { if (para.isNotEmpty()) para.append(' '); para.append(t) }
            }
        }
        flushPara()
        footer()
        doc.finishPage(page)
        val out = ByteArrayOutputStream()
        doc.writeTo(out)
        doc.close()
        return out.toByteArray()
    }

    private fun makeDocument(topic: String, style: String, imgPrompt: String) {
        update("Writing document...")
        stopWake()
        val my = gen
        io.execute {
            try {
                maxTok = 2400
                val md = try { writeDoc(topic, style) } finally { maxTok = 450 }
                var bmp: Bitmap? = null
                if (imgPrompt.isNotBlank()) {
                    update("Creating cover image...")
                    try {
                        val b = fetchImage(imgPrompt)
                        bmp = BitmapFactory.decodeByteArray(b, 0, b.size)
                    } catch (e: Exception) {}
                }
                update("Building PDF...")
                val pdf = buildPdf(md, bmp)
                var title = "document"
                for (ln in md.split("\n")) if (ln.trim().startsWith("# ")) { title = ln.trim().substring(2); break }
                val slug = title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(40).ifEmpty { "document" }
                val name = "ultron-" + slug + "-" + (System.currentTimeMillis() % 100000) + ".pdf"
                val uri = saveFile(name, "application/pdf", pdf, "Download/Ultron")
                main.post {
                    if (my != gen) return@post
                    if (uri == null) reply("I wrote the document but could not save it.", false)
                    else {
                        rememberFile(uri, "application/pdf", name)
                        openFile(uri, "application/pdf")
                        reply("Your PDF is ready. It is saved in Downloads, in the Ultron folder. Say share it if you want to send it.", true)
                    }
                }
            } catch (e: Exception) {
                val m = e.message ?: "unknown error"
                main.post { reply("I could not make that document. $m", false) }
            }
        }
    }

    private fun shareLast(what: String, app: String): String? {
        val i: Intent
        if (what == "text") {
            val txt = prefs.getString("last_a", "") ?: ""
            if (txt.isBlank()) return "I have nothing to share yet."
            i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, txt)
        } else {
            val u = prefs.getString("last_uri", "") ?: ""
            if (u.isEmpty()) return "I have not made anything to share yet."
            val mime = prefs.getString("last_mime", "*/*") ?: "*/*"
            i = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, Uri.parse(u)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        var direct = false
        if (app.isNotBlank()) {
            val pkg = findApp(app)?.second?.component?.packageName
            if (pkg != null) { i.setPackage(pkg); direct = true }
        }
        val out = if (direct) i else Intent.createChooser(i, "Share")
        return if (launch(out)) null else "I could not open sharing."
    }

    private fun copyText(text: String) {
        val t = if (text.isBlank()) (prefs.getString("last_a", "") ?: "") else text
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Ultron", t))
    }

    private fun addCalendar(title: String, start: String, minutes: Int): String? {
        val d = try { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).parse(start) } catch (e: Exception) { null } ?: return "I did not get the date and time."
        val begin = d.time
        val end = begin + maxOf(minutes, 15) * 60000L
        val i = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
        if (!launch(i)) return "I could not open the calendar."
        val acc = UltronAccess.inst
        if (acc != null) agentIo.execute {
            try { Thread.sleep(2200) } catch (e: Exception) {}
            acc.waitClick("Save", true, 8000)
        }
        return null
    }

    private fun setBrightness(level: Int): String? {
        if (!Settings.System.canWrite(this)) return "Allow brightness control first. It is in Ultron settings, under phone control."
        Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, level.coerceIn(0, 100) * 255 / 100)
        return null
    }

    private fun briefingData(): String {
        val now = SimpleDateFormat("EEEE d MMMM yyyy, h:mm a", Locale.getDefault()).format(Date())
        val home = prefs.getString("home", "")!!.trim()
        var w = "no home city is set"
        if (home.isNotEmpty()) w = try { weather(home) } catch (e: Exception) { "weather unavailable" }
        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val batt = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val arr = notes()
        val nt = StringBuilder()
        for (k in maxOf(0, arr.length() - 10) until arr.length()) nt.append(arr.getString(k)).append("; ")
        return "Briefing data: now $now. Weather: $w. Phone battery $batt%. Saved notes: $nt"
    }

    private fun registerScreen() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (!running) return
                val allowed = prefs.getBoolean("wake_off", true)
                if (allowed) return
                when (i?.action) {
                    Intent.ACTION_SCREEN_OFF -> if (speechService != null) { stopWake(); update("Paused while the screen is off") }
                    Intent.ACTION_SCREEN_ON -> if (speechService == null && !capturing) startWake()
                }
            }
        }
        val f = IntentFilter()
        f.addAction(Intent.ACTION_SCREEN_OFF)
        f.addAction(Intent.ACTION_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED) else registerReceiver(r, f)
        screenReceiver = r
    }

    /* ---------- speech out ---------- */
    private fun applyVoice(t: TextToSpeech, text: String) {
        val isTamil = text.any { it in '\u0B80'..'\u0BFF' }
        val vname = prefs.getString("voice", "") ?: ""
        var set = false
        if (vname.isNotEmpty() && !isTamil) {
            val v = t.voices?.firstOrNull { it.name == vname }
            if (v != null) { t.voice = v; set = true }
        }
        if (!set) t.language = if (isTamil) Locale("ta", "IN") else Locale("en", "IN")
        t.setPitch(prefs.getFloat("pitch", 0.75f))
        t.setSpeechRate(prefs.getFloat("rate", 1.0f))
    }

    private fun queueSpeak(text: String) {
        val clean = text.replace(Regex("[*_#`>~]"), "").replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return
        val t = tts
        if (t == null || !ttsReady) return
        applyVoice(t, clean)
        uttPending++
        spokeAny = true
        update("Speaking...")
        t.speak(clean, TextToSpeech.QUEUE_ADD, null, "u" + System.nanoTime())
    }

    private fun speak(text: String, listen: Boolean) {
        listenAfter = listen
        val t = tts
        if (t == null || !ttsReady) { afterSpeak(); return }
        try { t.stop() } catch (e: Exception) {}
        uttPending = 0
        streamOpen = false
        queueSpeak(text)
        if (uttPending == 0) afterSpeak()
    }

    private fun uttDone() {
        if (uttPending > 0) uttPending--
        if (uttPending == 0 && !streamOpen) afterSpeak()
    }

    private fun afterSpeak() {
        if (!running) return
        val act = afterAction
        if (act != null) { afterAction = null; act(); return }
        if (listenAfter) {
            listenAfter = false
            main.postDelayed({ startCapture(true) }, 150)
        } else {
            startWake()
        }
    }

    /* ---------- floating bubble ---------- */
    private fun openApp() {
        try { startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
    }

    private fun snap(wm: WindowManager, box: View, lp: WindowManager.LayoutParams, size: Int) {
        val sw = resources.displayMetrics.widthPixels
        val target = if (lp.x + size / 2 < sw / 2) 0 else sw - size
        val va = ValueAnimator.ofInt(lp.x, target)
        va.duration = 200
        va.addUpdateListener {
            lp.x = it.animatedValue as Int
            try { wm.updateViewLayout(box, lp) } catch (e: Exception) {}
        }
        va.start()
        main.postDelayed({ prefs.edit().putInt("bx", lp.x).putInt("by", lp.y).apply() }, 260)
    }

    private fun bubbleTouch(wm: WindowManager, box: View, lp: WindowManager.LayoutParams, size: Int, d: Float): View.OnTouchListener {
        return object : View.OnTouchListener {
            var sx = 0
            var sy = 0
            var tx = 0f
            var ty = 0f
            var moved = false
            var longFired = false
            val longRun = Runnable { if (!moved) { longFired = true; openApp() } }
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = lp.x; sy = lp.y; tx = e.rawX; ty = e.rawY
                        moved = false; longFired = false
                        main.postDelayed(longRun, 650)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = e.rawX - tx
                        val dy = e.rawY - ty
                        if (Math.abs(dx) > 12 * d || Math.abs(dy) > 12 * d) { moved = true; main.removeCallbacks(longRun) }
                        if (moved) {
                            lp.x = (sx + dx).toInt()
                            lp.y = (sy + dy).toInt()
                            try { wm.updateViewLayout(box, lp) } catch (ex: Exception) {}
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        main.removeCallbacks(longRun)
                        if (moved) snap(wm, box, lp, size)
                        else if (!longFired) forceListen()
                    }
                }
                return true
            }
        }
    }

    private fun showBubble() {
        if (bubbleBox != null || !running) return
        if (!Settings.canDrawOverlays(this)) return
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val d = resources.displayMetrics.density
            val size = (76 * d).toInt()
            val orb = OrbView(this)
            orb.bubble = true
            orb.state = stateOf(prefs.getString("status", "") ?: "")
            val box = FrameLayout(this)
            box.addView(orb, FrameLayout.LayoutParams(size, size))
            val lp = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT)
            lp.gravity = Gravity.TOP or Gravity.START
            lp.x = prefs.getInt("bx", resources.displayMetrics.widthPixels - size)
            lp.y = prefs.getInt("by", (resources.displayMetrics.heightPixels * 0.35f).toInt())
            box.setOnTouchListener(bubbleTouch(wm, box, lp, size, d))
            wm.addView(box, lp)
            bubbleBox = box
            bubbleOrb = orb
        } catch (e: Exception) {}
    }

    private fun hideBubble() {
        val b = bubbleBox ?: return
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeView(b)
        } catch (e: Exception) {}
        bubbleBox = null
        bubbleOrb = null
    }

    override fun onDestroy() {
        running = false
        capturing = false
        gen++
        agentGen++
        hideBubble()
        try { screenReceiver?.let { unregisterReceiver(it) } } catch (e: Exception) {}
        stopWake()
        tts?.shutdown()
        io.shutdownNow()
        audioIo.shutdownNow()
        agentIo.shutdownNow()
        try { wakeLock?.release() } catch (e: Exception) {}
        prefs.edit().putBoolean("running", false).putString("status", "Stopped.").apply()
        super.onDestroy()
    }

    companion object {
        @Volatile var level = 0f
        const val CHANNEL = "ultron"
        const val ID = 1
        const val ACTION_LISTEN = "com.sakthi.ultron.LISTEN"
        const val ACTION_STOP = "com.sakthi.ultron.STOP"
        const val ACTION_SHOW_BUBBLE = "com.sakthi.ultron.SHOW_BUBBLE"
        const val ACTION_HIDE_BUBBLE = "com.sakthi.ultron.HIDE_BUBBLE"
    }
}
