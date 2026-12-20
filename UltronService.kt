package com.sakthi.ultron

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener as VoskListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.IOException
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class UltronService : Service(), TextToSpeech.OnInitListener {

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var prefs: SharedPreferences
    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var running = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val history = ArrayList<Pair<String, String>>()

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
        if (intent?.action == ACTION_LISTEN) {
            if (running) main.post { forceListen() }
            return START_STICKY
        }
        val n = notif("Starting...")
        if (Build.VERSION.SDK_INT >= 30) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(ID, n)
        running = true
        main.post { startWake() }
        return START_STICKY
    }

    override fun onInit(statusCode: Int) {
        ttsReady = statusCode == TextToSpeech.SUCCESS
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { main.post { startWake() } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { main.post { startWake() } }
        })
    }

    private fun notif(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Ultron")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun update(text: String) {
        prefs.edit().putString("status", text).apply()
        getSystemService(NotificationManager::class.java).notify(ID, notif(text))
    }

    private fun tamil() = prefs.getBoolean("ta", false)

    /* ---------- wake word (offline, Vosk) ---------- */
    private var voskModel: Model? = null
    private var speechService: SpeechService? = null
    private val wakeRe = Regex("ultron|altron|oltron|ultran|ultrun|alteron|ultraon|alltron|alttron|altran|ultrin|ultern|alterron|oltran|hultron")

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
            update("Say \"Ultron\"")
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
        prefs.edit().putString("status", "Heard: $t").apply()
        val compact = t.lowercase().replace(" ", "")
        if (wakeRe.containsMatchIn(compact)) main.post { onWake() }
    }

    private fun forceListen() {
        stopWake()
        update("Listening...")
        main.postDelayed({ listen() }, 600)
    }

    private fun onWake() {
        if (!running || speechService == null) return
        stopWake()
        update("Listening...")
        main.postDelayed({ listen() }, 600)
    }

    /* ---------- speech in ---------- */
    private fun listen() {
        if (!running) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            update("Speech recognition is not available on this phone.")
            return
        }
        recognizer?.destroy()
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(p: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(b: Bundle?) {}
            override fun onEvent(t: Int, b: Bundle?) {}
            override fun onError(code: Int) {
                main.post {
                    update("Did not catch that (speech error $code). Back to waiting...")
                    main.postDelayed({ startWake() }, 1800)
                }
            }
            override fun onResults(b: Bundle?) {
                val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (t.isNullOrBlank()) main.post {
                    update("Heard nothing. Back to waiting...")
                    main.postDelayed({ startWake() }, 1500)
                } else main.post { ask(t) }
            }
        })
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (tamil()) "ta-IN" else "en-IN")
        r.startListening(i)
    }

    /* ---------- brain ---------- */
    private fun local(q: String): String? {
        val l = q.lowercase()
        if (Regex("what('?s| is) the time|what time|time now").containsMatchIn(l))
            return "It is " + SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()) + "."
        if (Regex("today'?s date|what('?s| is) the date|what day").containsMatchIn(l))
            return "Today is " + SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date()) + "."
        return null
    }

    private fun sys(): String {
        val who = prefs.getString("who", "")!!.trim()
        return "You are Ultron, a sharp, calm, slightly menacing but loyal voice assistant on a phone. " +
            (if (who.isNotEmpty()) "The user is $who. " else "") +
            "Your replies are spoken aloud, so keep them under 3 short sentences, plain speech, no markdown, no lists, no emojis. Be direct and honest. " +
            (if (tamil()) "Always reply in Tamil script." else "If the user speaks Tamil, reply in Tamil.")
    }

    private fun ask(q: String) {
        val quick = local(q)
        if (quick != null) { speak(quick); return }
        update("Thinking...")
        io.execute {
            try {
                val reply = callBrain(q)
                history.add(Pair("user", q)); history.add(Pair("assistant", reply))
                main.post { speak(reply) }
            } catch (e: Exception) {
                val m = e.message ?: "unknown error"
                main.post { update("Error: $m"); speak("I hit an error.") }
            }
        }
    }

    private fun callBrain(q: String): String {
        val proxy = prefs.getString("proxy", "")!!.trim()
        val pass = prefs.getString("pass", "")!!.trim()
        val model = prefs.getString("model", "nvidia/nemotron-3.5-lightning-30b-a3b")!!.trim()
        if (proxy.isEmpty() || pass.isEmpty()) throw Exception("Add proxy link and passcode in the app")

        val msgs = JSONArray()
        msgs.put(JSONObject().put("role", "system").put("content", sys()))
        for (h in history.takeLast(10)) msgs.put(JSONObject().put("role", h.first).put("content", h.second))
        msgs.put(JSONObject().put("role", "user").put("content", q))
        val body = JSONObject()
            .put("model", model).put("stream", false).put("max_tokens", 500).put("temperature", 0.7)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
            .put("messages", msgs)

        val c = URL(proxy).openConnection() as HttpURLConnection
        c.requestMethod = "POST"
        c.connectTimeout = 15000
        c.readTimeout = 40000
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("X-Ultron-Pass", pass)
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = c.responseCode
        val txt = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val msg = try { JSONObject(txt).getJSONObject("error").getString("message") } catch (e: Exception) { "HTTP $code" }
            throw Exception(msg)
        }
        val content = JSONObject(txt).getJSONArray("choices").getJSONObject(0)
            .getJSONObject("message").optString("content", "").trim()
        if (content.isEmpty()) throw Exception("Model sent an empty answer")
        return content
    }

    /* ---------- speech out ---------- */
    private fun speak(text: String) {
        val t = tts
        if (t == null || !ttsReady) { startWake(); return }
        val clean = text.replace(Regex("[*_#`>~]"), "").replace(Regex("\\s+"), " ").trim()
        t.language = if (tamil()) Locale("ta", "IN") else Locale("en", "IN")
        t.setPitch(0.55f)
        t.setSpeechRate(0.95f)
        update("Speaking...")
        t.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "u")
    }

    override fun onDestroy() {
        running = false
        stopWake()
        recognizer?.destroy()
        tts?.shutdown()
        io.shutdownNow()
        try { wakeLock?.release() } catch (e: Exception) {}
        prefs.edit().putString("status", "Stopped.").apply()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "ultron"
        const val ID = 1
        const val ACTION_LISTEN = "com.sakthi.ultron.LISTEN"
    }
}
