package com.sakthi.ultron

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.app.SearchManager
import android.provider.MediaStore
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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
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

class UltronService : Service(), TextToSpeech.OnInitListener {

    private class Hit(val name: String, val number: String, val score: Int)

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val audioIo = Executors.newSingleThreadExecutor()
    private lateinit var prefs: SharedPreferences
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var running = false
    @Volatile private var capturing = false
    @Volatile private var gen = 0
    private var listenAfter = false
    private var pending: (() -> Unit)? = null
    private var afterAction: (() -> Unit)? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val history = ArrayList<Pair<String, String>>()
    private var voskModel: Model? = null
    private var speechService: SpeechService? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences("ultron", Context.MODE_PRIVATE)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Ultron", NotificationManager.IMPORTANCE_LOW))
        tts = TextToSpeech(this, this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ultron:wake")
        wakeLock?.acquire()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_LISTEN -> { if (running) main.post { forceListen() }; return START_STICKY }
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
        main.post { startWake() }
        return START_STICKY
    }

    override fun onInit(statusCode: Int) {
        ttsReady = statusCode == TextToSpeech.SUCCESS
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { main.post { afterSpeak() } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { main.post { afterSpeak() } }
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

    private fun update(text: String) {
        prefs.edit().putString("status", text).apply()
        getSystemService(NotificationManager::class.java).notify(ID, notif(text))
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
        capturing = false
        listenAfter = false
        pending = null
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
        update("Listening...")
        main.postDelayed({
            if (!running || my != gen) return@postDelayed
            if (!isFollow) beep()
            capturing = true
            audioIo.execute {
                try { Thread.sleep(if (isFollow) 150 else 300) } catch (e: Exception) {}
                val pcm = try { capture(if (isFollow) 6000L else 8000L, my) } catch (e: Exception) { null }
                capturing = false
                main.post { onCaptured(pcm, isFollow, my) }
            }
        }, 450)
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
                if (elapsed < 300) { noise += rms; noiseN++; continue }
                val floor = if (noiseN > 0) noise / noiseN else 150.0
                val thr = maxOf(350.0, floor * 3.0 + 150.0)
                if (rms > thr) {
                    if (speechStart < 0) speechStart = now
                    lastVoice = now
                }
                if (speechStart >= 0 && now - lastVoice > 1100) break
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
        if (code !in 200..299) {
            val msg = try { JSONObject(txt).getJSONObject("error").getString("message") } catch (e: Exception) { "HTTP $code" }
            throw Exception(msg)
        }
        return JSONObject(txt).optString("text", "").trim()
    }

    private fun onCaptured(pcm: ByteArray?, isFollow: Boolean, my: Int) {
        if (!running || my != gen) return
        if (pcm == null) {
            if (isFollow) {
                pending = null
                startWake()
            } else {
                update("Did not hear anything.")
                main.postDelayed({ startWake() }, 1500)
            }
            return
        }
        update("Thinking...")
        val data = wav(pcm)
        io.execute {
            try {
                val text = transcribe(data)
                main.post {
                    if (my != gen) return@post
                    if (text.length < 2) {
                        if (isFollow) { pending = null; startWake() } else { update("Did not catch that."); main.postDelayed({ startWake() }, 1500) }
                    } else handleUtterance(text)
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
        if (Regex("^(stop|stop listening|that'?s all|that is all|thanks|thank you|bye|goodbye|cancel|never ?mind)$").matches(l)) {
            reply("Okay.", false)
            return
        }
        val cmd = command(l)
        if (cmd != null) { reply(cmd, pending != null); return }
        val loc = local(l)
        if (loc != null) { reply(loc, false); return }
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
            reply(if (ok) "Message to $name is ready. Tap send." + hint() else "I could not open the message.", false)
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

    /* ---------- brain: friend + phone-action router ---------- */
    private class Resp(val say: String, val act: JSONObject?)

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
        for (k in 0 until arr.length()) nt.append(arr.getString(k)).append("; ")
        val tools = """
Tools you can put in "do" (use exactly these field names):
{"type":"open_app","name":"whatsapp"}
{"type":"call","who":"name or number"}
{"type":"message","who":"name","text":"message text","app":"whatsapp"}   (app is whatsapp or sms)
{"type":"alarm","hour":7,"minute":30}   (24 hour clock)
{"type":"timer","seconds":300,"label":"tea"}
{"type":"flashlight","on":true}
{"type":"volume","level":60}   or   {"type":"volume","dir":"up"}   (dir is up or down)
{"type":"media","cmd":"pause"}   (pause, play, next, previous)
{"type":"play_music","query":"song or artist"}   (starts playing it in the music app)
{"type":"youtube","query":"..."}
{"type":"navigate","place":"..."}
{"type":"google","query":"..."}
{"type":"settings","page":"wifi"}   (wifi, bluetooth, location, settings)
{"type":"note","text":"..."}
{"type":"identify_song"}   (listens to music playing nearby and names it)
{"type":"search","query":"..."}   (look up facts; you will then receive the results)
{"type":"weather","place":"Chennai"}   (you will then receive the weather data)
""".trimIndent()
        val sb = StringBuilder()
        sb.append("You are Ultron, ").append(if (who.isNotEmpty()) "$who's" else "the user's")
        sb.append(" close friend and personal AI who lives inside their Android phone. ")
        sb.append("Talk like a warm, funny, real friend: casual, natural, never robotic or formal, with a bit of banter. ")
        sb.append("Your words are spoken aloud: usually 1 to 3 short sentences, up to 6 if they ask you to explain; no lists, no markdown, no emojis. ")
        sb.append("Share real opinions and recommendations, and use what you know. If the user mixes Tamil and English, reply the same way (Tamil in Tamil script). ")
        sb.append("You CAN control this phone with the tools below. NEVER say you have no access, can't do it, or that you are just an AI for anything the tools cover. Just do it. ")
        sb.append("Reply with exactly ONE JSON object and nothing else: {\"say\":\"what you speak\",\"do\":null}. ")
        sb.append("Put a tool object in \"do\" when the user wants something done, with a short friendly \"say\". Use \"do\":null for normal chat.\n")
        sb.append(tools).append("\n")
        sb.append("Rules: for facts that may be recent or that you are not sure about (news, sports, prices, songs, lyrics, movies, people), FIRST reply {\"say\":\"\",\"do\":{\"type\":\"search\",\"query\":\"...\"}}. ")
        sb.append("For weather use the weather tool. You cannot sing or hum, but you can tell who sang what and play any song with play_music. ")
        sb.append("Never mention JSON or tools to the user.\n")
        sb.append("Context: it is ").append(now).append(". Phone battery ").append(batt).append("%. ")
        if (home.isNotEmpty()) sb.append("The user lives in ").append(home).append(". ")
        if (nt.isNotEmpty()) sb.append("Notes the user saved: ").append(nt).append(". ")
        return sb.toString()
    }

    private fun errMsg(txt: String, code: Int): String =
        try { JSONObject(txt).getJSONObject("error").getString("message") } catch (e: Exception) { "HTTP $code" }

    private fun chat(msgs: JSONArray): String {
        val pass = prefs.getString("pass", "")!!.trim()
        if (proxyBase().isEmpty() || pass.isEmpty()) throw Exception("Add proxy link and passcode in Settings")
        var lastErr = "no model answered"
        val list = models()
        for ((idx, model) in list.withIndex()) {
            try {
                val body = JSONObject().put("model", model).put("stream", false)
                    .put("max_tokens", 450).put("temperature", 0.7).put("messages", msgs)
                if (model.contains("nemotron")) body.put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                val c = URL(proxyBase() + "/").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.connectTimeout = 15000
                c.readTimeout = if (idx < list.size - 1) 25000 else 40000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("X-Ultron-Pass", pass)
                c.outputStream.use { it.write(body.toString().toByteArray()) }
                val code = c.responseCode
                val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
                if (code !in 200..299) { lastErr = errMsg(txt, code); continue }
                val content = JSONObject(txt).getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").optString("content", "")
                val cleaned = content.replace(Regex("(?s)<think>.*?</think>"), "").trim()
                if (cleaned.isEmpty()) { lastErr = "empty answer from $model"; continue }
                return cleaned
            } catch (e: Exception) {
                lastErr = e.message ?: e.toString()
            }
        }
        throw Exception(lastErr)
    }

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

    private fun llm(q: String, extra: String?): Resp {
        val msgs = JSONArray()
        msgs.put(JSONObject().put("role", "system").put("content", sys()))
        for (h in history.takeLast(12)) msgs.put(JSONObject().put("role", h.first).put("content", h.second))
        msgs.put(JSONObject().put("role", "user").put("content", if (extra == null) q else q + "\n\n" + extra))
        return parse(chat(msgs))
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
        io.execute {
            try {
                var resp = llm(q, null)
                var rounds = 0
                while (rounds < 2) {
                    val a = resp.act ?: break
                    val t = a.optString("type")
                    val extra: String = when (t) {
                        "search" -> "Search results for \"" + a.optString("query") + "\":\n" + webSearch(a.optString("query"))
                        "weather" -> "Weather data:\n" + weather(a.optString("place"))
                        else -> ""
                    }
                    if (extra.isEmpty()) break
                    update("Looking it up...")
                    resp = llm(q, extra + "\n\nNow answer the user's request in your friendly voice using this information. Reply with JSON and \"do\":null.")
                    rounds++
                }
                val fin = resp
                history.add(Pair("user", q)); history.add(Pair("assistant", fin.say))
                main.post { finish(fin) }
            } catch (e: Exception) {
                val m = e.message ?: "unknown error"
                main.post { update("Error: $m"); reply("I hit an error. $m", false) }
            }
        }
    }

    private fun finish(r: Resp) {
        val act = r.act
        var say = r.say
        var type = ""
        if (act != null) {
            type = act.optString("type")
            val out = perform(act)
            if (out != null) say = out
        }
        if (say.isEmpty()) say = "Hmm, I could not work that out. Try again?"
        val launchy = setOf("open_app", "play_music", "youtube", "navigate", "google", "message", "call", "settings", "alarm", "timer")
        if (launchy.contains(type)) say += hint()
        reply(say, pending != null || act == null)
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
            "youtube" -> { youtubeSearch(a.optString("query")); return null }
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
        }
        return null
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

    /* ---------- speech out ---------- */
    private fun speak(text: String, listen: Boolean) {
        listenAfter = listen
        val t = tts
        if (t == null || !ttsReady) { afterSpeak(); return }
        val clean = text.replace(Regex("[*_#`>~]"), "").replace(Regex("\\s+"), " ").trim()
        val isTamil = clean.any { it in '\u0B80'..'\u0BFF' }
        t.language = if (isTamil) Locale("ta", "IN") else Locale("en", "IN")
        t.setPitch(0.62f)
        t.setSpeechRate(1.0f)
        update("Speaking...")
        t.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "u")
    }

    private fun afterSpeak() {
        if (!running) return
        val act = afterAction
        if (act != null) { afterAction = null; act(); return }
        if (listenAfter) {
            listenAfter = false
            main.postDelayed({ startCapture(true) }, 400)
        } else {
            startWake()
        }
    }

    override fun onDestroy() {
        running = false
        capturing = false
        gen++
        stopWake()
        tts?.shutdown()
        io.shutdownNow()
        audioIo.shutdownNow()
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
    }
}
