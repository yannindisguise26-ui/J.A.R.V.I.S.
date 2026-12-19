package com.jarvis.assistant

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.app.DownloadManager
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
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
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
import java.util.Locale

class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private companion object {
        const val REQ_WAKE = 4101
    }

    private lateinit var webView: WebView
    private lateinit var audioManager: AudioManager
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private val ttsLock = Any()

    private var pageReady = false
    private var pendingWakeSource: String? = null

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

    // ------------------------------------------------------------------
    // Text to speech
    // ------------------------------------------------------------------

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
        // If the music stream is muted, route speech through the notification stream
        // so Jarvis can still confirm "Audio muted".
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

    // ------------------------------------------------------------------
    // App launching
    // ------------------------------------------------------------------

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

    // ------------------------------------------------------------------
    // Wake service helpers
    // ------------------------------------------------------------------

    private fun wakePrefs() = getSharedPreferences(JarvisWakeService.PREFS, Context.MODE_PRIVATE)

    private fun notifyWakeState() {
        runOnUiThread {
            webView.evaluateJavascript(
                "if(window.onWakeStateChanged){window.onWakeStateChanged();}",
                null
            )
        }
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
        if (requestCode != REQ_WAKE) return
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk) {
            beginWakeService()
        } else {
            toast("Microphone permission is required for Wake Guard")
            notifyWakeState()
        }
    }

    override fun onDestroy() {
        try {
            webView.removeJavascriptInterface("JarvisAndroid")
            webView.stopLoading()
            webView.destroy()
        } catch (e: Exception) {
            // ignore
        }
        tts?.let {
            try {
                it.stop()
                it.shutdown()
            } catch (e: Exception) {
                // ignore
            }
        }
        tts = null
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // JavaScript bridge
    // ------------------------------------------------------------------

    private inner class JarvisBridge {

        @JavascriptInterface
        fun getDeviceStats(): String {
            val o = JSONObject()
            try {
                // Battery
                val bi = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val level = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                val plugged = bi?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                val battery = if (level >= 0 && scale > 0) Math.round(level * 100f / scale) else -1
                o.put("battery", battery)
                o.put("charging", plugged != 0)

                // RAM
                val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                val gb = 1024.0 * 1024.0 * 1024.0
                val usedMem = mi.totalMem - mi.availMem
                val ramPct = if (mi.totalMem > 0) Math.round(usedMem * 100.0 / mi.totalMem).toInt() else 0
                o.put("ramPct", ramPct)
                o.put("ramUsedGb", Math.round(usedMem / gb * 10.0) / 10.0)
                o.put("ramTotalGb", Math.round(mi.totalMem / gb * 10.0) / 10.0)

                // Storage
                val st = StatFs(Environment.getDataDirectory().path)
                val totalBytes = st.blockCountLong * st.blockSizeLong
                val freeBytes = st.availableBlocksLong * st.blockSizeLong
                o.put("storageFreeGb", Math.round(freeBytes / gb * 10.0) / 10.0)
                o.put("storageTotalGb", Math.round(totalBytes / gb * 10.0) / 10.0)

                // Network / Wi-Fi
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

                // Audio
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

        // ---------------- Wake Guard ----------------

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
    }
}
