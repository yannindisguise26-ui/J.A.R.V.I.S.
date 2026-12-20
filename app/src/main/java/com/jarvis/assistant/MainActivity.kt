package com.jarvis.assistant

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Color
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var webView: WebView
    private val handler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady = false

    @Volatile
    private var pageReady = false

    private var commandRecognizer: SpeechRecognizer? = null
    private var listening = false
    private var wakeListenStarted = false
    private var pendingWakeGreeting = false
    private var torchCameraId: String? = null

    @Volatile
    private var appCountCache = -1

    private val prefs: SharedPreferences by lazy {
        getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
    }

    private val wakeFallback = Runnable { beginWakeListen() }
    private val listenTimeout = Runnable { finishListening() }
    private val resumeWake = Runnable { JarvisWakeService.isPausedForCommand = false }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}

        override fun onDone(utteranceId: String?) {
            if (utteranceId == "WAKE_LISTEN") runOnUiThread { beginWakeListen() }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            if (utteranceId == "WAKE_LISTEN") runOnUiThread { beginWakeListen() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupWebView()
        initTts()
        requestInitialPermissions()
        handleWakeIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        destroyCommandRecognizer()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
        }
        tts = null
        JarvisWakeService.isPausedForCommand = false
        try {
            webView.destroy()
        } catch (e: Exception) {
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
    }

    private fun setupWebView() {
        webView = WebView(this)
        webView.setBackgroundColor(Color.parseColor("#05080d"))
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.allowFileAccess = true
        s.mediaPlaybackRequiresUserGesture = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageReady = true
            }
        }
        webView.addJavascriptInterface(JarvisBridge(), "JarvisAndroid")
        setContentView(webView)
        webView.loadUrl("file:///android_asset/hud.html")
    }

    private fun requestInitialPermissions() {
        if (Build.VERSION.SDK_INT < 23) return
        val need = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 77)
    }

    private fun hasMic(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun callJs(script: String) {
        val task = Runnable {
            try {
                webView.evaluateJavascript(script, null)
            } catch (e: Exception) {
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.run() else runOnUiThread(task)
    }

    private fun showTranscript(text: String) {
        callJs("window.showTranscript && window.showTranscript(" + JSONObject.quote(text) + ")")
    }

    private fun initTts() {
        tts = TextToSpeech(this, TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts
                if (engine != null) {
                    selectVoice(engine)
                    engine.setPitch(0.76f)
                    engine.setSpeechRate(1.04f)
                    engine.setOnUtteranceProgressListener(progressListener)
                    ttsReady = true
                    runOnUiThread { onTtsReady() }
                }
            }
        })
    }

    private fun onTtsReady() {
        if (pendingWakeGreeting && !wakeListenStarted) {
            pendingWakeGreeting = false
            handler.removeCallbacks(wakeFallback)
            speak("Yes sir, I'm listening", "WAKE_LISTEN")
            handler.postDelayed(wakeFallback, 4500L)
        }
    }

    private fun isFemaleVoice(v: Voice): Boolean {
        val n = v.name.lowercase()
        val markers = listOf("female", "gba", "gbc", "gbg", "sfg", "tpc", "tpf")
        return markers.any { n.contains(it) }
    }

    private fun pickBest(list: List<Voice>): Voice? {
        return list.sortedBy { if (it.isNetworkConnectionRequired) 1 else 0 }.firstOrNull()
    }

    private fun selectVoice(engine: TextToSpeech) {
        try {
            engine.setLanguage(Locale.UK)
        } catch (e: Exception) {
        }
        var chosen: Voice? = null
        try {
            val all: List<Voice> = (engine.voices ?: emptySet<Voice>()).toList()
            val gb = all.filter {
                it.locale.language.equals("en", true) && it.locale.country.equals("GB", true)
            }
            val us = all.filter {
                it.locale.language.equals("en", true) && it.locale.country.equals("US", true)
            }
            val gbMarkers = listOf("male", "gbd", "gbb", "rjs", "daniel", "arthur", "oliver")
            val usMarkers = listOf("male", "iom", "tpd", "sfb", "iol")
            chosen = pickBest(gb.filter { v ->
                val n = v.name.lowercase()
                !isFemaleVoice(v) && gbMarkers.any { n.contains(it) }
            })
            if (chosen == null) chosen = pickBest(gb.filter { !isFemaleVoice(it) })
            if (chosen == null) {
                chosen = pickBest(us.filter { v ->
                    val n = v.name.lowercase()
                    !isFemaleVoice(v) && usMarkers.any { n.contains(it) }
                })
            }
            if (chosen == null) chosen = pickBest(gb)
        } catch (e: Exception) {
            chosen = null
        }
        try {
            if (chosen != null) {
                engine.setVoice(chosen)
            } else {
                engine.setLanguage(Locale.UK)
            }
        } catch (e: Exception) {
        }
    }

    private fun speak(text: String, id: String = "GENERIC") {
        if (!ttsReady) return
        val engine = tts ?: return
        try {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
        } catch (e: Exception) {
        }
    }

    private fun handleWakeIntent(i: Intent?) {
        if (i != null && i.getBooleanExtra("WAKE_TRIGGER", false)) {
            i.removeExtra("WAKE_TRIGGER")
            runWakeSequence()
        }
    }

    private fun runWakeSequence() {
        wakeListenStarted = false
        JarvisWakeService.isPausedForCommand = true
        if (pageReady) callJs("window.triggerWakeAnimation && window.triggerWakeAnimation()")
        handler.removeCallbacks(wakeFallback)
        if (ttsReady) {
            pendingWakeGreeting = false
            speak("Yes sir, I'm listening", "WAKE_LISTEN")
            handler.postDelayed(wakeFallback, 4500L)
        } else {
            pendingWakeGreeting = true
            handler.postDelayed(wakeFallback, 2200L)
        }
    }

    private fun beginWakeListen() {
        if (wakeListenStarted) return
        wakeListenStarted = true
        pendingWakeGreeting = false
        handler.removeCallbacks(wakeFallback)
        startCommandListening()
    }

    fun startCommandListening() {
        if (!hasMic()) {
            requestInitialPermissions()
            return
        }
        if (listening) return
        JarvisWakeService.isPausedForCommand = true
        handler.removeCallbacks(resumeWake)
        try {
            tts?.stop()
        } catch (e: Exception) {
        }
        destroyCommandRecognizer()
        callJs("window.setListeningState && window.setListeningState(true)")
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            finishListening()
            return
        }
        try {
            val r = SpeechRecognizer.createSpeechRecognizer(this)
            commandRecognizer = r
            r.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onError(error: Int) {
                    finishListening()
                }

                override fun onResults(results: Bundle?) {
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = list?.firstOrNull()
                    finishListening()
                    if (text != null && text.isNotBlank()) handleVoiceCommand(text)
                }

                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
            intent.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
            listening = true
            handler.removeCallbacks(listenTimeout)
            handler.postDelayed(listenTimeout, 12000L)
            r.startListening(intent)
        } catch (e: Exception) {
            finishListening()
        }
    }

    private fun destroyCommandRecognizer() {
        val r = commandRecognizer
        commandRecognizer = null
        if (r != null) {
            try {
                r.cancel()
            } catch (e: Exception) {
            }
            try {
                r.destroy()
            } catch (e: Exception) {
            }
        }
    }

    private fun finishListening() {
        handler.removeCallbacks(listenTimeout)
        destroyCommandRecognizer()
        listening = false
        callJs("window.setListeningState && window.setListeningState(false)")
        handler.removeCallbacks(resumeWake)
        handler.postDelayed(resumeWake, 800L)
    }

    private fun normalize(raw: String): String {
        var t = raw.lowercase().trim()
        t = t.replace("a.m.", "am").replace("p.m.", "pm")
        t = t.replace(Regex("[,!?]"), " ")
        t = t.replace(Regex("\\s+"), " ").trim()
        t = t.trimEnd('.')
        t = t.replace(Regex("^(?:hey |ok |okay )?jarvis\\s+"), "")
        return t.trim()
    }

    fun handleVoiceCommand(rawText: String) {
        val t = normalize(rawText)
        if (t.isEmpty()) return
        showTranscript(rawText)
        if (handleDeviceControls(t)) return
        if (handleMedia(t)) return
        if (handleInAppActions(t)) return
        if (handleOpenApp(t)) return
        if (handleUtilities(t)) return
        runAiFallback(rawText)
    }

    private fun requireAccessibility(): JarvisAccessibilityService? {
        val svc = JarvisAccessibilityService.instance
        if (svc == null) {
            speak("Please enable App Control first")
            openAccessibilityScreen()
        }
        return svc
    }

    private fun openAccessibilityScreen() {
        try {
            val i = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
        } catch (e: Exception) {
        }
    }

    private fun handleDeviceControls(t: String): Boolean {
        if (handleVolume(t)) return true
        if (handleFlashlight(t)) return true
        if (handleQuickSettings(t)) return true
        if (handleSystemActions(t)) return true
        return false
    }

    private fun handleVolume(t: String): Boolean {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val m1 = Regex("\\b(?:volume|sound)\\s*(?:level\\s*)?(?:to|at|=)?\\s*(\\d{1,3})\\b").find(t)
        val m2 = Regex("\\b(\\d{1,3})\\s*(?:%|percent)\\s*(?:volume|sound)\\b").find(t)
        val value = m1?.groupValues?.get(1)?.toIntOrNull() ?: m2?.groupValues?.get(1)?.toIntOrNull()
        if (value != null) {
            val pct = value.coerceIn(0, 100)
            val target = Math.round(pct * maxVol / 100f)
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
                speak("Volume set to $pct percent")
            } catch (e: Exception) {
                speak("I am unable to change the volume")
            }
            return true
        }
        if (Regex("\\b(max|maximum|full) volume\\b|\\bvolume (to )?(max|maximum|full)\\b").containsMatchIn(t)) {
            try {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, AudioManager.FLAG_SHOW_UI)
                speak("Maximum volume")
            } catch (e: Exception) {
            }
            return true
        }
        if (Regex("\\bvolume up\\b|\\b(increase|raise|turn up) (the )?volume\\b|\\blouder\\b").containsMatchIn(t)) {
            try {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            } catch (e: Exception) {
            }
            return true
        }
        if (Regex("\\bvolume down\\b|\\b(decrease|lower|reduce|turn down) (the )?volume\\b|\\bquieter\\b").containsMatchIn(t)) {
            try {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            } catch (e: Exception) {
            }
            return true
        }
        if (Regex("\\bunmute\\b").containsMatchIn(t)) {
            try {
                if (Build.VERSION.SDK_INT >= 23) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                } else {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol / 2, AudioManager.FLAG_SHOW_UI)
                }
            } catch (e: Exception) {
            }
            return true
        }
        if (Regex("\\bmute\\b").containsMatchIn(t)) {
            try {
                if (Build.VERSION.SDK_INT >= 23) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                } else {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                }
            } catch (e: Exception) {
            }
            return true
        }
        return false
    }

    private fun setTorch(on: Boolean): Boolean {
        return try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            var id = torchCameraId
            if (id == null) {
                for (cid in cm.cameraIdList) {
                    val ch = cm.getCameraCharacteristics(cid)
                    val flash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
                    val facing = ch.get(CameraCharacteristics.LENS_FACING)
                    if (flash == true && facing == CameraCharacteristics.LENS_FACING_BACK) {
                        id = cid
                        break
                    }
                }
            }
            if (id == null) {
                for (cid in cm.cameraIdList) {
                    val ch = cm.getCameraCharacteristics(cid)
                    val flash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)
                    if (flash == true) {
                        id = cid
                        break
                    }
                }
            }
            if (id == null) {
                false
            } else {
                cm.setTorchMode(id, on)
                torchCameraId = id
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun handleFlashlight(t: String): Boolean {
        if (!Regex("flash ?light|torch").containsMatchIn(t)) return false
        val on = !Regex("\\b(off|disable|stop|kill)\\b").containsMatchIn(t)
        if (setTorch(on)) {
            speak(if (on) "Flashlight on, sir" else "Flashlight off")
        } else {
            speak("The flashlight is unavailable on this device")
        }
        return true
    }

    private fun desiredFrom(t: String): Boolean? {
        if (Regex("\\b(off|disable|deactivate|disconnect)\\b").containsMatchIn(t)) return false
        if (Regex("\\b(on|enable|activate|connect)\\b").containsMatchIn(t)) return true
        return null
    }

    private fun handleQuickSettings(t: String): Boolean {
        if (Regex("screen record|record (the )?screen|screen recording").containsMatchIn(t)) {
            val svc = requireAccessibility() ?: return true
            val stop = Regex("\\b(stop|end|finish)\\b").containsMatchIn(t)
            if (stop) {
                svc.toggleQuickSetting(listOf("screen record", "screen recorder"), false, false)
            } else {
                svc.toggleQuickSetting(listOf("screen record", "screen recorder"), true, true)
            }
            speak("Right away, sir")
            return true
        }
        val desired = desiredFrom(t)
        val verb = Regex("\\b(turn|switch|toggle|enable|disable|activate|deactivate|set|put|start|stop)\\b").containsMatchIn(t)
        if (!verb && desired == null) return false
        var keys: List<String>? = null
        if (t.contains("hotspot") || t.contains("hot spot")) {
            keys = listOf("hotspot", "hot spot")
        } else if (t.contains("airplane") || t.contains("aeroplane") || t.contains("flight mode")) {
            keys = listOf("airplane", "aeroplane")
        } else if (t.contains("do not disturb") || Regex("\\bdnd\\b").containsMatchIn(t)) {
            keys = listOf("do not disturb")
        } else if (t.contains("bluetooth")) {
            keys = listOf("bluetooth")
        } else if (Regex("wi-?\\s?fi").containsMatchIn(t)) {
            keys = listOf("wi-fi", "wifi", "internet")
        } else if (t.contains("rotate") || t.contains("rotation")) {
            keys = listOf("auto-rotate", "rotate")
        }
        if (keys == null) return false
        val svc = requireAccessibility() ?: return true
        svc.toggleQuickSetting(keys, desired, false)
        speak("Right away, sir")
        return true
    }

    private fun handleSystemActions(t: String): Boolean {
        if (Regex("screen ?shot").containsMatchIn(t)) {
            val svc = requireAccessibility() ?: return true
            svc.takeScreenshot()
            return true
        }
        if (Regex("lock (the )?(screen|tablet|device)").containsMatchIn(t)) {
            val svc = requireAccessibility() ?: return true
            svc.lockScreen()
            return true
        }
        if (Regex("^(open|launch) (the )?settings( app)?$").containsMatchIn(t)) {
            try {
                val i = Intent(Settings.ACTION_SETTINGS)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
            } catch (e: Exception) {
            }
            return true
        }
        if (Regex("^(open|show) (the )?(notifications|notification panel|notification shade)$").containsMatchIn(t)) {
            val svc = requireAccessibility() ?: return true
            svc.openNotifications()
            return true
        }
        if (Regex("^(open|show) (the )?quick settings$|^quick settings$").containsMatchIn(t)) {
            val svc = requireAccessibility() ?: return true
            svc.openQuickSettings()
            return true
        }
        return false
    }

    private fun isInstalled(pkg: String): Boolean {
        return try {
            packageManager.getLaunchIntentForPackage(pkg) != null
        } catch (e: Exception) {
            false
        }
    }

    private fun sendMediaKey(code: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun playOnSpotify(query: String) {
        val pkg = "com.spotify.music"
        var launched = false
        if (isInstalled(pkg)) {
            try {
                val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
                i.setPackage(pkg)
                i.putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
                i.putExtra(android.app.SearchManager.QUERY, query)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                launched = true
            } catch (e: Exception) {
            }
            if (!launched) {
                try {
                    val i = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(query)))
                    i.setPackage(pkg)
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(i)
                    launched = true
                } catch (e: Exception) {
                }
            }
        }
        if (launched) {
            speak("Playing $query on Spotify")
            JarvisAccessibilityService.instance?.scheduleAutoPlay("spotify", query)
        } else {
            speak("Spotify is not available")
        }
    }

    private fun playOnYoutube(query: String) {
        val pkg = "com.google.android.youtube"
        var launched = false
        if (isInstalled(pkg)) {
            try {
                val i = Intent(Intent.ACTION_SEARCH)
                i.setPackage(pkg)
                i.putExtra("query", query)
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                launched = true
            } catch (e: Exception) {
            }
        }
        if (!launched) {
            try {
                val i = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(query))
                )
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                launched = true
            } catch (e: Exception) {
            }
        }
        if (launched) {
            speak("Playing $query on YouTube")
            JarvisAccessibilityService.instance?.scheduleAutoPlay("youtube", query)
        } else {
            speak("YouTube is not available")
        }
    }

    private fun handleMedia(t: String): Boolean {
        val spA = Regex("^(?:please )?play (.+?) (?:on|in|using|with) spotify$").find(t)
        if (spA != null) {
            playOnSpotify(spA.groupValues[1].trim())
            return true
        }
        val spB = Regex("^(?:please )?open spotify (?:and|then) play (.+)$").find(t)
        if (spB != null) {
            playOnSpotify(spB.groupValues[1].trim())
            return true
        }
        val ytA = Regex("^(?:please )?play (.+?) (?:on|in|using|with) youtube$").find(t)
        if (ytA != null) {
            playOnYoutube(ytA.groupValues[1].trim())
            return true
        }
        val ytB = Regex("^(?:please )?open youtube (?:and|then) play (.+)$").find(t)
        if (ytB != null) {
            playOnYoutube(ytB.groupValues[1].trim())
            return true
        }
        if (Regex("^(please )?(pause|stop)( the)?( music| song| video| playback| it)?$").matches(t)) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            return true
        }
        if (Regex("^(please )?(resume|continue|unpause|play)( the)?( music| song| video| playback)?$").matches(t)) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            return true
        }
        if (Regex("\\b(next song|next track|next video|skip)\\b").containsMatchIn(t)) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            return true
        }
        if (Regex("\\b(previous song|previous track|last song|previous video)\\b").containsMatchIn(t)) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            return true
        }
        val generic = Regex("^(?:please )?play (.+)$").find(t)
        if (generic != null) {
            playOnSpotify(generic.groupValues[1].trim())
            return true
        }
        return false
    }

    private fun handleInAppActions(t: String): Boolean {
        if (Regex("^(go back|press back|back)$").matches(t)) {
            val svc = requireAccessibility() ?: return true
            svc.pressBack()
            return true
        }
        if (Regex("^(go home|go to home|go to home screen|home screen|press home|home)$").matches(t)) {
            val svc = requireAccessibility() ?: return true
            svc.pressHome()
            return true
        }
        if (Regex("^(recent apps|recents|show recent apps|open recent apps|open recents)$").matches(t)) {
            val svc = requireAccessibility() ?: return true
            svc.openRecents()
            return true
        }
        val sc = Regex("^scroll (down|up)").find(t)
        if (sc != null) {
            val svc = requireAccessibility() ?: return true
            svc.scrollScreen(sc.groupValues[1])
            return true
        }
        val tap = Regex("^(?:tap|click|press|touch)(?: on)?(?: the)? (.+)$").find(t)
        if (tap != null) {
            val svc = requireAccessibility() ?: return true
            val label = tap.groupValues[1].trim()
            if (!svc.clickByText(label)) speak("I could not find $label on the screen")
            return true
        }
        return false
    }

    @Suppress("DEPRECATION")
    private fun launchableApps(): List<ResolveInfo> {
        val i = Intent(Intent.ACTION_MAIN)
        i.addCategory(Intent.CATEGORY_LAUNCHER)
        return try {
            packageManager.queryIntentActivities(i, 0)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun findApp(query: String): ResolveInfo? {
        var best: ResolveInfo? = null
        var bestScore = 0
        val words = query.split(" ").filter { it.length >= 3 }
        for (ri in launchableApps()) {
            val label = ri.loadLabel(packageManager).toString().lowercase()
            var score: Int
            if (label == query) {
                score = 100
            } else if (label.startsWith(query)) {
                score = 80
            } else if (label.contains(query)) {
                score = 60
            } else if (label.length >= 3 && query.contains(label)) {
                score = 50
            } else {
                var c = 0
                for (w in words) {
                    if (label.contains(w)) c++
                }
                score = c * 10
            }
            if (score > bestScore) {
                bestScore = score
                best = ri
            }
        }
        return if (bestScore >= 10) best else null
    }

    private fun handleOpenApp(t: String): Boolean {
        val m = Regex("^(?:please )?(?:open|launch)\\s+(?:the )?(.+?)(?: app| application)?$").find(t) ?: return false
        val q = m.groupValues[1].trim()
        if (q.isEmpty()) return false
        val ri = findApp(q)
        if (ri == null) {
            speak("I could not find an app called $q")
            return true
        }
        try {
            val launch = packageManager.getLaunchIntentForPackage(ri.activityInfo.packageName)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                speak("Opening " + ri.loadLabel(packageManager).toString())
            } else {
                speak("I could not open $q")
            }
        } catch (e: Exception) {
            speak("I could not open $q")
        }
        return true
    }

    private fun readBattery(): Int {
        return try {
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        } catch (e: Exception) {
            -1
        }
    }

    private fun handleUtilities(t: String): Boolean {
        if (t.contains("timer")) {
            val m = Regex("(\\d+)\\s*(seconds?|secs?|minutes?|mins?|hours?|hrs?)").find(t)
            if (m != null) {
                val n = m.groupValues[1].toIntOrNull() ?: 0
                val u = m.groupValues[2]
                val mult = when {
                    u.startsWith("h") -> 3600
                    u.startsWith("m") -> 60
                    else -> 1
                }
                val seconds = n * mult
                if (seconds > 0) {
                    try {
                        val i = Intent(AlarmClock.ACTION_SET_TIMER)
                        i.putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                        i.putExtra(AlarmClock.EXTRA_MESSAGE, "J.A.R.V.I.S.")
                        i.putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(i)
                        speak("Timer set for $n " + m.groupValues[2])
                    } catch (e: Exception) {
                        speak("I could not set the timer")
                    }
                    return true
                }
            }
        }
        if (t.contains("alarm")) {
            val m = Regex("alarm\\s*(?:for|at)?\\s*(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?").find(t)
            if (m != null) {
                var hour = m.groupValues[1].toIntOrNull() ?: 0
                val minute = m.groupValues[2].toIntOrNull() ?: 0
                val suffix = m.groupValues[3]
                if (suffix == "pm" && hour < 12) hour += 12
                if (suffix == "am" && hour == 12) hour = 0
                if (hour in 0..23 && minute in 0..59) {
                    try {
                        val i = Intent(AlarmClock.ACTION_SET_ALARM)
                        i.putExtra(AlarmClock.EXTRA_HOUR, hour)
                        i.putExtra(AlarmClock.EXTRA_MINUTES, minute)
                        i.putExtra(AlarmClock.EXTRA_MESSAGE, "J.A.R.V.I.S.")
                        i.putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(i)
                        speak("Alarm set, sir")
                    } catch (e: Exception) {
                        speak("I could not set the alarm")
                    }
                    return true
                }
            }
        }
        if (Regex("\\b(what time|current time|time is it|the time)\\b").containsMatchIn(t)) {
            val now = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            speak("It is $now")
            return true
        }
        if (t.contains("battery")) {
            val level = readBattery()
            if (level >= 0) speak("Battery is at $level percent") else speak("Battery level is unavailable")
            return true
        }
        return false
    }

    private fun runAiFallback(query: String) {
        val engine = prefs.getString("ai_engine", "perplexity") ?: "perplexity"
        val enc = URLEncoder.encode(query, "UTF-8")
        val url = if (engine == "chatgpt") {
            "https://chatgpt.com/?q=$enc"
        } else {
            "https://www.perplexity.ai/search?q=$enc"
        }
        try {
            val i = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            speak(if (engine == "chatgpt") "Consulting ChatGPT, sir" else "Consulting Perplexity, sir")
        } catch (e: Exception) {
            speak("I could not reach the AI brain")
        }
    }

    private fun toggleWakeGuardInternal() {
        if (JarvisWakeService.isRunning) {
            stopService(Intent(this, JarvisWakeService::class.java))
            return
        }
        if (!hasMic()) {
            requestInitialPermissions()
            return
        }
        val i = Intent(this, JarvisWakeService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        } catch (e: Exception) {
            speak("Unable to start wake guard")
        }
    }

    inner class JarvisBridge {

        @JavascriptInterface
        fun startCommandListening() {
            runOnUiThread { this@MainActivity.startCommandListening() }
        }

        @JavascriptInterface
        fun askAi(query: String) {
            runOnUiThread { handleVoiceCommand(query) }
        }

        @JavascriptInterface
        fun setAiEngine(engine: String) {
            val value = if (engine.lowercase().contains("chat")) "chatgpt" else "perplexity"
            prefs.edit().putString("ai_engine", value).apply()
        }

        @JavascriptInterface
        fun getAiEngine(): String {
            return prefs.getString("ai_engine", "perplexity") ?: "perplexity"
        }

        @JavascriptInterface
        fun toggleWakeGuard() {
            runOnUiThread { toggleWakeGuardInternal() }
        }

        @JavascriptInterface
        fun isWakeGuardRunning(): Boolean {
            return JarvisWakeService.isRunning
        }

        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean {
            return JarvisAccessibilityService.isEnabled()
        }

        @JavascriptInterface
        fun openAccessibilitySettings() {
            runOnUiThread { openAccessibilityScreen() }
        }

        @JavascriptInterface
        fun getBatteryLevel(): Int {
            return readBattery()
        }

        @JavascriptInterface
        fun getInstalledAppCount(): Int {
            if (appCountCache < 0) appCountCache = launchableApps().size
            return appCountCache
        }
    }
}
