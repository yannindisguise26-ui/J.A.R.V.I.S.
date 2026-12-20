package com.jarvis.assistant

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.DownloadManager
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private companion object {
        const val REQ_WAKE = 4101
        const val REQ_CMD = 4102
        const val PREFS_MAIN = "jarvis_main_prefs"
        const val KEY_AI = "ai_engine"
    }

    private lateinit var webView: WebView
    private lateinit var audioManager: AudioManager
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private val ttsLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var pageReady = false
    private var pendingWakeSource: String? = null

    private var cmdRecognizer: SpeechRecognizer? = null
    private var cmdActive = false
    private val cmdTimeout = Runnable { finishCommand() }
    private val cmdLaunch = Runnable { launchCommandRecognizer() }

    private var appCache: List<Pair<String, String>> = emptyList()
    private var appCacheAt = 0L
    private val appLock = Any()

    private val rxAlnum = Regex("[^a-z0-9]")
    private val rxPlayOn = Regex("^play (.+?) (?:on|in|using|with|from) (spotify|you ?tube music|you ?tube|music)$")
    private val rxOpenPlay = Regex("^(?:open|launch|start) (spotify|you ?tube music|you ?tube|music) (?:and|then) play (.+)$")
    private val rxPlayBare = Regex("^play (.+)$")
    private val rxPause = Regex("^(?:pause|stop|pause (?:the )?(?:music|song|video|playback)|stop (?:the )?(?:music|song|playback))$")
    private val rxResume = Regex("^(?:resume|play|continue|unpause|play (?:the |some )?(?:music|song)|resume (?:the )?(?:music|song|playback))$")
    private val rxNext = Regex("^(?:next|skip|next (?:song|track)|skip (?:this )?(?:song|track))$")
    private val rxPrev = Regex("^(?:previous|previous (?:song|track)|last (?:song|track)|go to previous (?:song|track))$")
    private val rxVolUp = Regex("^(?:volume up|turn (?:the )?volume up|louder|turn it up|increase (?:the )?volume|raise (?:the )?volume)$")
    private val rxVolDown = Regex("^(?:volume down|turn (?:the )?volume down|quieter|turn it down|lower (?:the )?volume|decrease (?:the )?volume|reduce (?:the )?volume)$")
    private val rxMute = Regex("^(?:mute|volume mute|mute (?:the )?(?:volume|audio|sound))$")
    private val rxUnmute = Regex("^(?:unmute|volume unmute|unmute (?:the )?(?:volume|audio|sound))$")
    private val rxBack = Regex("^(?:go back|back|press back|navigate back|go to the previous screen)$")
    private val rxHome = Regex("^(?:go home|home|press home|go to (?:the )?home screen|home screen|show home screen)$")
    private val rxRecents = Regex("^(?:recent apps|recents|recent|show recent apps|open recent apps|open recents|show recents|app switcher)$")
    private val rxNotif = Regex("^(?:(?:open|show|pull down) (?:the )?notifications?|notification shade)$")
    private val rxScroll = Regex("^(?:scroll|swipe|page) (up|down)$")
    private val rxTap = Regex("^(?:tap|click|press|touch|select) (?:on )?(.+)$")
    private val rxTimerA = Regex("^(?:(?:set|start|create) )?(?:a |an )?timer(?: (?:for|of))? (.+)$")
    private val rxTimerB = Regex("^(?:set|start|create) (?:a |an )?(.+?) timer$")
    private val rxAlarm = Regex("^(?:set|create|add) (?:an? )?alarm (?:for|at) (\\d{1,2})(?::(\\d{2}))? ?(am|pm)?$")
    private val rxAlarm2 = Regex("^wake me (?:up )?(?:at|by) (\\d{1,2})(?::(\\d{2}))? ?(am|pm)?$")
    private val rxTime = Regex("^(?:what(?:'s| is)? (?:the )?time(?: is it)?|what time is it(?: now)?|current time|tell me the time|time)$")
    private val rxBattery = Regex("^(?:what(?:'s| is)? (?:the |my )?battery(?: level| percentage| status)?|battery(?: level| percentage| status)?|how much battery(?: do i have| is left| left)?(?: left)?)$")
    private val rxOpen = Regex("^(?:open|launch|start|run) (?:the )?(?:app )?(.+?)(?: app)?$")
    private val rxAsk = Regex("^(?:ask(?: (?:ai|perplexity|chat ?gpt))?|search for|search|google|look up) ")
    private val rxDuration = Regex("\\b(\\d+(?:\\.\\d+)?|half|an|a|one|two|three|four|five|six|seven|eight|nine|ten)\\s*(hours?|hrs?|minutes?|mins?|seconds?|secs?)\\b")
    private val numWords = mapOf(
        "a" to 1.0, "an" to 1.0, "one" to 1.0, "two" to 2.0, "three" to 3.0, "four" to 4.0,
        "five" to 5.0, "six" to 6.0, "seven" to 7.0, "eight" to 8.0, "nine" to 9.0, "ten" to 10.0,
        "half" to 0.5
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableWakeScreenFlags()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        tts = TextToSpeech(this, this)

        webView = WebView(this)
        webView.setBackgroundColor(Color.parseColor("#060b10"))
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        configureWebView()
        setContentView(webView)

        webView.addJavascriptInterface(JarvisBridge(), "JarvisAndroid")
        webView.loadUrl("file:///android_asset/hud.html")

        hideSystemUi()
        handleWakeIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            enableWakeScreenFlags()
            hideSystemUi()
            handleWakeIntent(intent)
        }
    }

    @Suppress("DEPRECATION")
    private fun enableWakeScreenFlags() {
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
            )
        }
    }

    private fun handleWakeIntent(i: Intent?) {
        if (i == null) return
        val src = i.getStringExtra(JarvisWakeService.EXTRA_TRIGGER) ?: return
        i.removeExtra(JarvisWakeService.EXTRA_TRIGGER)
        pendingWakeSource = if (src == "CLAP") "CLAP" else "VOICE"
        deliverWake()
    }

    private fun deliverWake() {
        val src = pendingWakeSource ?: return
        if (!pageReady) return
        pendingWakeSource = null
        webView.evaluateJavascript(
            "if(window.onJarvisWokenUp){window.onJarvisWokenUp('" + src + "');}",
            null
        )
        speakText("Yes sir, I'm listening")
        mainHandler.postDelayed({ startCommandListeningInternal() }, 1200L)
    }

    @Suppress("DEPRECATION")
    private fun configureWebView() {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.allowFileAccess = true
        s.allowContentAccess = false
        s.mediaPlaybackRequiresUserGesture = false
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.allowUniversalAccessFromFileURLs = true
        s.allowFileAccessFromFileURLs = true
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                pageReady = true
                deliverWake()
            }
        }
        webView.webChromeClient = WebChromeClient()
    }

    @Suppress("DEPRECATION")
    private fun hideSystemUi() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            val controller = window.insetsController
            if (controller != null) {
                controller.hide(WindowInsets.Type.systemBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        hideSystemUi()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) return
        val t = tts ?: return
        val r = t.setLanguage(Locale.US)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            t.setLanguage(Locale.getDefault())
        }
        t.setPitch(0.85f)
        t.setSpeechRate(0.95f)
        val queued = synchronized(ttsLock) {
            ttsReady = true
            val q = pendingSpeech
            pendingSpeech = null
            q
        }
        if (queued != null) speakNow(queued)
    }

    private fun speakText(text: String) {
        val ready = synchronized(ttsLock) {
            if (!ttsReady) pendingSpeech = text
            ttsReady
        }
        if (ready) speakNow(text)
    }

    private fun speakNow(text: String) {
        val t = tts ?: return
        val params = Bundle()
        if (audioManager.isStreamMute(AudioManager.STREAM_MUSIC)) {
            params.putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_NOTIFICATION)
        }
        t.speak(text, TextToSpeech.QUEUE_FLUSH, params, "jarvis_" + System.currentTimeMillis())
    }

    private fun toast(msg: String) {
        runOnUiThread {
            Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun emitJs(script: String) {
        runOnUiThread {
            try {
                if (::webView.isInitialized) webView.evaluateJavascript(script, null)
            } catch (e: Exception) {
            }
        }
    }

    private fun reply(text: String) {
        speakText(text)
        emitJs("if(window.onCommandReply){window.onCommandReply(" + JSONObject.quote(text) + ");}")
    }

    private fun startSafe(intent: Intent): Boolean {
        return try {
            startActivity(intent)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun launchPackage(pkg: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return startSafe(intent)
    }

    private fun launchFirstPackage(pkgs: List<String>): Boolean {
        for (p in pkgs) {
            if (launchPackage(p)) return true
        }
        return false
    }

    private fun launchUri(url: String): Boolean {
        return startSafe(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun isInstalled(pkg: String): Boolean {
        return packageManager.getLaunchIntentForPackage(pkg) != null
    }

    private fun launchTarget(raw: String): Boolean {
        return when (raw.trim().lowercase(Locale.ROOT)) {
            "youtube" -> launchPackage("com.google.android.youtube") ||
                    launchUri("https://www.youtube.com")
            "chrome" -> launchPackage("com.android.chrome") ||
                    launchUri("https://www.google.com")
            "settings" -> startSafe(Intent(Settings.ACTION_SETTINGS))
            "wifi" -> startSafe(Intent(Settings.ACTION_WIFI_SETTINGS))
            "display" -> startSafe(Intent(Settings.ACTION_DISPLAY_SETTINGS))
            "files" -> launchFirstPackage(
                listOf(
                    "com.google.android.documentsui",
                    "com.android.documentsui",
                    "com.lenovo.FileBrowser2",
                    "com.lenovo.filemanager",
                    "com.google.android.apps.nbu.files"
                )
            ) || startSafe(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
            "camera" -> startSafe(Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA))
            "calculator" -> launchFirstPackage(
                listOf(
                    "com.google.android.calculator",
                    "com.android.calculator2",
                    "com.sec.android.app.popupcalculator",
                    "com.lenovo.calculator"
                )
            ) || startSafe(
                Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALCULATOR)
            )
            "browser" -> launchUri("https://www.google.com")
            "home", "desk", "desktop" -> startSafe(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            )
            else -> false
        }
    }

    private fun wakePrefs() = getSharedPreferences(JarvisWakeService.PREFS, Context.MODE_PRIVATE)

    private fun mainPrefs() = getSharedPreferences(PREFS_MAIN, Context.MODE_PRIVATE)

    private fun aiEngine(): String {
        return if (mainPrefs().getString(KEY_AI, "perplexity") == "chatgpt") "chatgpt" else "perplexity"
    }

    private fun accessibilityOn(): Boolean {
        if (JarvisAccessibilityService.isEnabled()) return true
        return try {
            val enabled = Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
            if (!enabled) {
                false
            } else {
                val list = Settings.Secure.getString(
                    contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                list.contains(packageName + "/") && list.contains("JarvisAccessibilityService")
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun notifyWakeState() {
        emitJs("if(window.onWakeStateChanged){window.onWakeStateChanged();}")
    }

    private fun beginWakeService() {
        JarvisWakeService.start(this)
        webView.postDelayed({ notifyWakeState() }, 900L)
    }

    private fun startWakeFlow() {
        val needed = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) {
            beginWakeService()
        } else {
            requestPermissions(needed.toTypedArray(), REQ_WAKE)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (requestCode == REQ_WAKE) {
            if (micOk) {
                beginWakeService()
            } else {
                toast("Microphone permission is required for Wake Guard")
                notifyWakeState()
            }
        } else if (requestCode == REQ_CMD) {
            if (micOk) {
                startCommandListeningInternal()
            } else {
                toast("Microphone permission is required for voice commands")
            }
        }
    }

    private val cmdListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!p.isNullOrBlank()) {
                emitJs("if(window.onCommandPartial){window.onCommandPartial(" + JSONObject.quote(p) + ");}")
            }
        }

        override fun onResults(results: Bundle?) {
            val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            mainHandler.post {
                if (cmdActive) {
                    finishCommand()
                    if (best.isNullOrBlank()) {
                        reply("I didn't catch that, sir.")
                    } else {
                        emitJs("if(window.onCommandHeard){window.onCommandHeard(" + JSONObject.quote(best) + ");}")
                        handleVoiceCommand(best)
                    }
                }
            }
        }

        override fun onError(error: Int) {
            mainHandler.post {
                if (cmdActive) {
                    finishCommand()
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        reply("I didn't catch that, sir.")
                    } else {
                        reply("Voice recognition error, sir.")
                    }
                }
            }
        }
    }

    private fun startCommandListeningInternal() {
        if (cmdActive) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_CMD)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            reply("Speech recognition is unavailable on this device, sir.")
            return
        }
        cmdActive = true
        JarvisWakeService.isPausedForCommand = true
        emitJs("if(window.onCommandState){window.onCommandState('listening');}")
        mainHandler.postDelayed(cmdLaunch, 700L)
        mainHandler.postDelayed(cmdTimeout, 14000L)
    }

    private fun launchCommandRecognizer() {
     if (!cmdActive) return
        try {
            val r = SpeechRecognizer.createSpeechRecognizer(this)
            r.setRecognitionListener(cmdListener)
            cmdRecognizer = r
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            r.startListening(i)
        } catch (e: Exception) {
            finishCommand()
            reply("Voice recognition failed to start, sir.")
        }
    }

    private fun finishCommand() {
        if (!cmdActive) return
        cmdActive = false
        mainHandler.removeCallbacks(cmdTimeout)
        mainHandler.removeCallbacks(cmdLaunch)
        try {
            cmdRecognizer?.cancel()
        } catch (e: Exception) {
        }
        try {
            cmdRecognizer?.destroy()
        } catch (e: Exception) {
        }
        cmdRecognizer = null
        JarvisWakeService.isPausedForCommand = false
        emitJs("if(window.onCommandState){window.onCommandState('idle');}")
    }

    private fun normalize(raw: String): String {
        var t = raw.lowercase(Locale.ROOT).trim()
        t = t.replace("a.m.", "am").replace("p.m.", "pm")
        t = t.replace(Regex("[^a-z0-9:'\\-\\s]"), " ")
        t = t.replace(Regex("\\s+"), " ").trim()
        t = t.replace(Regex("^(?:(?:hey|ok|okay) )?(?:jarvis|travis|jarvas)\\b ?"), "")
        t = t.replace(Regex("^(?:please|can you|could you|would you) "), "")
        t = t.replace(Regex(" please$"), "")
        return t.trim()
    }

    private fun handleVoiceCommand(rawText: String) {
        val t = normalize(rawText)
        if (t.isEmpty()) {
            reply("I didn't catch that, sir.")
            return
        }

        var m = rxPlayOn.matchEntire(t)
        if (m != null) {
            playOn(m.groupValues[2], m.groupValues[1])
            return
        }
        m = rxOpenPlay.matchEntire(t)
        if (m != null) {
            playOn(m.groupValues[1], m.groupValues[2])
            return
        }

        if (rxPause.matches(t)) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
            reply("Paused, sir.")
            return
        }
        if (rxResume.matches(t)) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
            reply("Resuming, sir.")
            return
        }
        if (rxNext.matches(t)) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
            reply("Skipping, sir.")
            return
        }
        if (rxPrev.matches(t)) {
            sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            reply("Previous track, sir.")
            return
        }
        if (rxVolUp.matches(t)) {
            adjustVolume(AudioManager.ADJUST_RAISE, "Volume up, sir.")
            return
        }
        if (rxVolDown.matches(t)) {
            adjustVolume(AudioManager.ADJUST_LOWER, "Volume down, sir.")
            return
        }
        if (rxMute.matches(t)) {
            adjustVolumeOnce(AudioManager.ADJUST_MUTE)
            reply("Audio muted, sir.")
            return
        }
        if (rxUnmute.matches(t)) {
            adjustVolumeOnce(AudioManager.ADJUST_UNMUTE)
            reply("Audio restored, sir.")
            return
        }

        if (rxBack.matches(t)) {
            runControl({ it.pressBack() }, "Going back, sir.", "I couldn't go back, sir.", true)
            return
        }
        if (rxHome.matches(t)) {
            runControl({ it.pressHome() }, "Going home, sir.", "I couldn't go home, sir.", false)
            return
        }
        if (rxRecents.matches(t)) {
            runControl({ it.openRecents() }, "Opening recent apps, sir.", "I couldn't open recent apps, sir.", false)
            return
        }
        if (rxNotif.matches(t)) {
            runControl({ it.openNotifications() }, "Opening notifications, sir.", "I couldn't open notifications, sir.", false)
            return
        }
        m = rxScroll.matchEntire(t)
        if (m != null) {
            val dir = m.groupValues[1]
            runControl({ it.scrollScreen(dir) }, "Scrolling $dir, sir.", "I couldn't scroll, sir.", true)
            return
        }
        m = rxTap.matchEntire(t)
        if (m != null) {
            val label = m.groupValues[1].trim()
            runControl(
                { it.clickByText(label) },
                "Tapping $label, sir.",
                "I couldn't find $label on the screen, sir.",
                true
            )
            return
        }

        m = rxTimerA.matchEntire(t) ?: rxTimerB.matchEntire(t)
        if (m != null) {
            setTimer(m.groupValues[1])
            return
        }
        m = rxAlarm.matchEntire(t) ?: rxAlarm2.matchEntire(t)
        if (m != null) {
            val h = m.groupValues[1].toInt()
            val mi = m.groupValues[2].ifEmpty { "0" }.toInt()
            setAlarm(h, mi, m.groupValues[3])
            return
        }
        if (rxTime.matches(t)) {
            val now = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
            reply("It is $now, sir.")
            return
        }
        if (rxBattery.matches(t)) {
            reply(batteryReport())
            return
        }

        m = rxOpen.matchEntire(t)
        if (m != null) {
            openAnyApp(m.groupValues[1].trim())
            return
        }

        m = rxPlayBare.matchEntire(t)
        if (m != null) {
            val q = m.groupValues[1].trim()
            if (isInstalled("com.spotify.music")) playSpotify(q) else playYoutube(q)
            return
        }

        aiFallback(rxAsk.replaceFirst(t, ""))
    }

    private fun playOn(serviceRaw: String, queryRaw: String) {
        val service = serviceRaw.replace(" ", "")
        val query = queryRaw.trim()
        if (query.isEmpty()) {
            reply("What should I play, sir?")
            return
        }
        when {
            service.startsWith("spotify") -> playSpotify(query)
            service == "youtubemusic" -> playYoutubeMusic(query)
            service.startsWith("youtube") -> playYoutube(query)
            else -> playGeneric(query)
        }
    }

    private fun playSpotify(query: String) {
        reply("Playing $query on Spotify, sir.")
        JarvisAccessibilityService.instance?.scheduleAutoPlay("spotify", query)
        val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
        i.setPackage("com.spotify.music")
        i.putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        i.putExtra(SearchManager.QUERY, query)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!startSafe(i)) {
            val uri = Intent(Intent.ACTION_VIEW, Uri.parse("spotify:search:" + Uri.encode(query)))
            if (!startSafe(uri)) {
                launchUri("https://open.spotify.com/search/" + Uri.encode(query))
            }
        }
    }

    private fun playYoutube(query: String) {
        reply("Playing $query on YouTube, sir.")
        JarvisAccessibilityService.instance?.scheduleAutoPlay("youtube", query)
        val i = Intent(Intent.ACTION_SEARCH)
        i.setPackage("com.google.android.youtube")
        i.putExtra(SearchManager.QUERY, query)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!startSafe(i)) {
            launchUri("https://www.youtube.com/results?search_query=" + Uri.encode(query))
        }
    }

    private fun playYoutubeMusic(query: String) {
        val pkg = "com.google.android.apps.youtube.music"
        if (!isInstalled(pkg)) {
            playYoutube(query)
            return
        }
        reply("Playing $query on YouTube Music, sir.")
        val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
        i.setPackage(pkg)
        i.putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        i.putExtra(SearchManager.QUERY, query)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!startSafe(i)) launchPackage(pkg)
    }

    private fun playGeneric(query: String) {
        if (isInstalled("com.spotify.music")) {
            playSpotify(query)
            return
        }
        val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
        i.putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
        i.putExtra(SearchManager.QUERY, query)
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (startSafe(i)) {
            reply("Playing $query, sir.")
        } else {
            playYoutube(query)
        }
    }

    private fun sendMediaKey(code: Int) {
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun adjustVolume(direction: Int, say: String) {
        try {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0)
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        } catch (e: SecurityException) {
        }
        reply(say)
    }

    private fun adjustVolumeOnce(direction: Int) {
        try {
            audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
        } catch (e: SecurityException) {
        }
    }

    private fun runControl(
        action: (JarvisAccessibilityService) -> Boolean,
        okText: String,
        failText: String,
        toBackground: Boolean
    ) {
        val svc = JarvisAccessibilityService.instance
        if (svc == null) {
            reply("App control is off, sir. Enable it in accessibility settings.")
            return
        }
        reply(okText)
        if (toBackground) moveTaskToBack(true)
        mainHandler.postDelayed({
            val ok = try {
                action(svc)
            } catch (e: Exception) {
                false
            }
            if (!ok) speakText(failText)
        }, if (toBackground) 800L else 200L)
    }

    private fun numWord(s: String): Double {
        return s.toDoubleOrNull() ?: (numWords[s] ?: 0.0)
    }

    private fun parseDuration(raw: String): Int {
        val s = raw
            .replace("an hour and a half", "1 hour 30 minutes")
            .replace("half an hour", "30 minutes")
            .replace("half a minute", "30 seconds")
        var total = 0.0
        for (m in rxDuration.findAll(s)) {
            val n = numWord(m.groupValues[1])
            val unit = m.groupValues[2]
            total += n * when {
                unit.startsWith("h") -> 3600.0
                unit.startsWith("m") -> 60.0
                else -> 1.0
            }
        }
        return total.toInt()
    }

    private fun describeDuration(sec: Int): String {
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        val parts = ArrayList<String>()
        if (h > 0) parts.add(h.toString() + (if (h == 1) " hour" else " hours"))
        if (m > 0) parts.add(m.toString() + (if (m == 1) " minute" else " minutes"))
        if (s > 0) parts.add(s.toString() + (if (s == 1) " second" else " seconds"))
        return parts.joinToString(" and ")
    }

    private fun setTimer(spec: String) {
        val seconds = parseDuration(spec)
        if (seconds <= 0) {
            reply("How long should the timer be, sir?")
            return
        }
        val secs = seconds.coerceIn(1, 86400)
        val i = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, secs)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis timer")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (startSafe(i)) {
            reply("Timer set for " + describeDuration(secs) + ", sir.")
        } else {
            reply("I couldn't set the timer, sir.")
        }
    }

    private fun setAlarm(hourRaw: Int, minute: Int, ampm: String) {
        var h = hourRaw
        if (h > 23 || minute > 59) {
            reply("That time doesn't look right, sir.")
            return
        }
        if (ampm == "pm" && h < 12) {
            h += 12
        } else if (ampm == "am" && h == 12) {
            h = 0
        } else if (ampm.isEmpty() && h in 1..12) {
            val now = Calendar.getInstance()
            val nowMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
            val am = (h % 12) * 60 + minute
            val pm = am + 720
            val dAm = if (am - nowMin <= 0) am - nowMin + 1440 else am - nowMin
            val dPm = if (pm - nowMin <= 0) pm - nowMin + 1440 else pm - nowMin
            h = if (dAm <= dPm) h % 12 else h % 12 + 12
        }
        val i = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, h)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_MESSAGE, "Jarvis alarm")
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        if (startSafe(i)) {
            val cal = Calendar.getInstance()
            cal.set(Calendar.HOUR_OF_DAY, h)
            cal.set(Calendar.MINUTE, minute)
            val shown = SimpleDateFormat("h:mm a", Locale.getDefault()).format(cal.time)
            reply("Alarm set for $shown, sir.")
        } else {
            reply("I couldn't set the alarm, sir.")
        }
    }

    private fun batteryReport(): String {
        val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        if (level < 0 || scale <= 0) return "Battery information is unavailable, sir."
        val pct = Math.round(level * 100f / scale)
        return "Battery is at " + pct + " percent" + (if (plugged != 0) " and charging" else "") + ", sir."
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }   
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }

    @Suppress("DEPRECATION")
    private fun launchableApps(): List<Pair<String, String>> {
        synchronized(appLock) {
            val now = SystemClock.elapsedRealtime()
            if (appCache.isNotEmpty() && now - appCacheAt < 60000L) return appCache
            val out = ArrayList<Pair<String, String>>()
            val seen = HashSet<String>()
            try {
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                for (ri in packageManager.queryIntentActivities(i, 0)) {
                    val pkg = ri.activityInfo.packageName
                    if (seen.add(pkg)) {
                        out.add(Pair(ri.loadLabel(packageManager).toString(), pkg))
                    }
                }
            } catch (e: Exception) {
            }
            appCache = out
            appCacheAt = now
            return out
        }
    }

    private fun findApp(name: String): Pair<String, String>? {
        val target = rxAlnum.replace(name.lowercase(Locale.ROOT), "")
        if (target.isEmpty()) return null
        var best: Pair<String, String>? = null
        var bestScore = 0
        for (app in launchableApps()) {
            val label = rxAlnum.replace(app.first.lowercase(Locale.ROOT), "")
            if (label.isEmpty()) continue
            val score = when {
                label == target -> 100
                label.startsWith(target) -> 85
                target.startsWith(label) && label.length >= 3 -> 75
                label.contains(target) && target.length >= 3 -> 70
                target.contains(label) && label.length >= 4 -> 60
                else -> {
                    val d = levenshtein(label, target)
                    if (target.length >= 4 && d <= 2) 55 - d else 0
                }
            }
            val current = best
            if (score > bestScore ||
                (score == bestScore && score > 0 && current != null && app.first.length < current.first.length)
            ) {
                bestScore = score
                best = app
            }
        }
        return if (bestScore >= 50) best else null
    }

    private fun openAnyApp(name: String) {
        val hit = findApp(name)
        if (hit != null) {
            val intent = packageManager.getLaunchIntentForPackage(hit.second)
            if (intent != null && startSafe(intent)) {
                reply("Opening " + hit.first + ", sir.")
                return
            }
        }
        if (launchTarget(name)) {
            reply("Opening $name, sir.")
            return
        }
        reply("I couldn't find an app called $name, sir.")
    }

    private fun aiFallback(query: String) {
        val q = query.trim()
        if (q.isEmpty()) {
            reply("What would you like to ask, sir?")
            return
        }
        val engine = aiEngine()
        val enc = URLEncoder.encode(q, "UTF-8")
        val url = if (engine == "chatgpt") {
            "https://chatgpt.com/?q=$enc"
        } else {
            "https://www.perplexity.ai/search?q=$enc"
        }
        reply(if (engine == "chatgpt") "Asking ChatGPT, sir." else "Asking Perplexity, sir.")
        if (!launchUri(url)) toast("Unable to open browser")
    }

    override fun onDestroy() {
        finishCommand()
        JarvisWakeService.isPausedForCommand = false
        mainHandler.removeCallbacksAndMessages(null)
        try {
            webView.removeJavascriptInterface("JarvisAndroid")
            webView.stopLoading()
            webView.destroy()
        } catch (e: Exception) {
        }
        tts?.let {
            try {
                it.stop()
                it.shutdown()
            } catch (e: Exception) {
            }
        }
        tts = null
        super.onDestroy()
    }

    private inner class JarvisBridge {

        @JavascriptInterface
        fun getDeviceStats(): String {
            val o = JSONObject()
            try {
                val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                val plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                val battery = if (level >= 0 && scale > 0) Math.round(level * 100f / scale) else -1
                o.put("battery", battery)
                o.put("charging", plugged != 0)

                val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                val gb = 1024.0 * 1024.0 * 1024.0
                val usedMem = mi.totalMem - mi.availMem
                val ramPct = if (mi.totalMem > 0) Math.round(usedMem * 100.0 / mi.totalMem).toInt() else 0
                o.put("ramPct", ramPct)
                o.put("ramUsedGb", Math.round(usedMem / gb * 10.0) / 10.0)
                o.put("ramTotalGb", Math.round(mi.totalMem / gb * 10.0) / 10.0)

                val st = StatFs(Environment.getDataDirectory().path)
                val totalBytes = st.blockCountLong * st.blockSizeLong
                val freeBytes = st.availableBlocksLong * st.blockSizeLong
                o.put("storageFreeGb", Math.round(freeBytes / gb * 10.0) / 10.0)
                o.put("storageTotalGb", Math.round(totalBytes / gb * 10.0) / 10.0)

                var network = "none"
                try {
                    val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                    val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                    if (caps != null) {
                        network = when {
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
                            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                            else -> "other"
                        }
                    }
                } catch (e: Exception) {
                    network = "none"
                }
                var wifiSignal = 0
                if (network == "wifi") {
                    try {
                        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                        @Suppress("DEPRECATION")
                        val info = wm.connectionInfo
                        val rssi = info?.rssi ?: -127
                        wifiSignal = ((rssi + 100) * 2).coerceIn(0, 100)
                    } catch (e: Exception) {
                        wifiSignal = 0
                    }
                }
                o.put("network", network)
                o.put("wifiConnected", network == "wifi")
                o.put("wifiSignal", wifiSignal)

                val vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                o.put("muted", audioManager.isStreamMute(AudioManager.STREAM_MUSIC))
                o.put("volume", if (maxVol > 0) vol * 100 / maxVol else 0)
                o.put("musicActive", audioManager.isMusicActive)
            } catch (e: Exception) {
                try {
                    o.put("error", e.toString())
                } catch (ignored: Exception) {
                }
            }
            return o.toString()
        }

        @JavascriptInterface
        fun openApp(target: String?) {
            val t = target ?: ""
            runOnUiThread {
                if (!launchTarget(t)) {
                    Toast.makeText(
                        this@MainActivity,
                        "Unable to open: " + t,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun toggleMute(): Boolean {
            try {
                val muted = audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
                audioManager.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    if (muted) AudioManager.ADJUST_UNMUTE else AudioManager.ADJUST_MUTE,
                    0
                )
            } catch (e: SecurityException) {
                toast("Unable to change mute state")
            }
            return audioManager.isStreamMute(AudioManager.STREAM_MUSIC)
        }

        @JavascriptInterface
        fun speak(text: String?) {
            if (text.isNullOrBlank()) return
            speakText(text)
        }

        @JavascriptInterface
        fun startWakeService() {
            runOnUiThread { startWakeFlow() }
        }

        @JavascriptInterface
        fun stopWakeService() {
            runOnUiThread {
                JarvisWakeService.stop(this@MainActivity)
                webView.postDelayed({ notifyWakeState() }, 600L)
            }
        }

        @JavascriptInterface
        fun isWakeServiceRunning(): Boolean {
            return JarvisWakeService.isRunning
        }

        @JavascriptInterface
        fun saveWakeConfig(voiceEnabled: Boolean, clapSensitivity: String?) {
            val s = (clapSensitivity ?: "MEDIUM").trim().uppercase(Locale.ROOT)
            val sens = if (s == "LOW" || s == "HIGH") s else "MEDIUM"
            wakePrefs().edit()
                .putBoolean(JarvisWakeService.KEY_VOICE, voiceEnabled)
                .putString(JarvisWakeService.KEY_CLAP, sens)
                .apply()
            if (JarvisWakeService.isRunning) {
                runOnUiThread { JarvisWakeService.start(this@MainActivity) }
            }
        }

        @JavascriptInterface
        fun getWakeConfig(): String {
            val o = JSONObject()
            try {
                val p = wakePrefs()
                o.put("voiceEnabled", p.getBoolean(JarvisWakeService.KEY_VOICE, false))
                o.put("clapSensitivity", p.getString(JarvisWakeService.KEY_CLAP, "MEDIUM") ?: "MEDIUM")
                o.put("hasOverlayPermission", Settings.canDrawOverlays(this@MainActivity))
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                o.put("isBatteryUnrestricted", pm.isIgnoringBatteryOptimizations(packageName))
                o.put("isRunning", JarvisWakeService.isRunning)
                o.put(
                    "micGranted",
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                )
            } catch (e: Exception) {
                try {
                    o.put("error", e.toString())
                } catch (ignored: Exception) {
                }
            }
            return o.toString()
        }

        @JavascriptInterface
        fun openOverlaySettings() {
            runOnUiThread {
                val withPkg = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + packageName)
                )
                if (!startSafe(withPkg)) {
                    if (!startSafe(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))) {
                        Toast.makeText(
                            this@MainActivity,
                            "Unable to open overlay settings",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun requestBatteryUnrestricted() {
            runOnUiThread {
                val direct = Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + packageName)
                )
                if (!startSafe(direct)) {
                    if (!startSafe(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) {
                        Toast.makeText(
                            this@MainActivity,
                            "Unable to open battery settings",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun startCommandListening() {
            runOnUiThread {
                if (cmdActive) finishCommand() else startCommandListeningInternal()
            }
        }

        @JavascriptInterface
        fun runCommand(text: String?) {
            val q = (text ?: "").trim()
            if (q.isEmpty()) return
            runOnUiThread { handleVoiceCommand(q) }
        }

        @JavascriptInterface
        fun askAi(query: String?) {
            val q = (query ?: "").trim()
            if (q.isEmpty()) return
            runOnUiThread { aiFallback(q) }
        }

        @JavascriptInterface
        fun setAiEngine(engine: String?) {
            val e = if ((engine ?: "").trim().lowercase(Locale.ROOT) == "chatgpt") "chatgpt" else "perplexity"
            mainPrefs().edit().putString(KEY_AI, e).apply()
        }

        @JavascriptInterface
        fun getAiEngine(): String {
            return aiEngine()
        }

        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean {
            return accessibilityOn()
        }

        @JavascriptInterface
        fun openAccessibilitySettings() {
            runOnUiThread {
                if (!startSafe(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))) {
                    Toast.makeText(
                        this@MainActivity,
                        "Unable to open accessibility settings",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        @JavascriptInterface
        fun getInstalledAppCount(): Int {
            return launchableApps().size
        }
    }
}
