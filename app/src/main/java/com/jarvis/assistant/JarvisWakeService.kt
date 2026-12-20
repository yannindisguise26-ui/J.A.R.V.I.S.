package com.jarvis.assistant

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
import android.graphics.drawable.Icon
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class JarvisWakeService : Service() {

    companion object {
        @Volatile
        var isRunning = false

        @Volatile
        var isPausedForCommand = false

        const val PREFS = "jarvis_wake_prefs"
        const val KEY_VOICE = "voice_enabled"
        const val KEY_CLAP = "clap_sensitivity"
        const val EXTRA_TRIGGER = "WAKE_TRIGGER"
        const val ACTION_STOP = "com.jarvis.assistant.ACTION_STOP_WAKE"

        private const val TAG = "JarvisWake"
        private const val CH_GUARD = "jarvis_guard"
        private const val CH_ALERT = "jarvis_alert"
        private const val NOTIF_GUARD = 1101
        private const val NOTIF_ALERT = 1102
        private const val COOLDOWN_MS = 3000L
        private const val RESTART_DELAY_MS = 1500L
        private const val SILENCE_MS = 2000L
        private const val MUSIC_THRESHOLD_BOOST = 1.35
        private const val MAX_THRESHOLD = 30000

        fun start(ctx: Context) {
            val i = Intent(ctx, JarvisWakeService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i)
            } else {
                ctx.startService(i)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, JarvisWakeService::class.java))
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var audioMgr: AudioManager
    private var cpuLock: PowerManager.WakeLock? = null

    private var audioRecord: AudioRecord? = null

    @Volatile
    private var clapRunning = false
    private var clapThread: Thread? = null

    @Volatile
    private var musicFlag = false

    @Volatile
    private var callFlag = false

    private var recognizer: SpeechRecognizer? = null
    private var voiceActive = false
    private var voiceErrors = 0
    private var beepMuted = false
    private var notifWasMuted = false
    private var systemWasMuted = false
    private var graceUntil = 0L
    private var lastBusyAt = -SILENCE_MS
    private var playbackRegistered = false

    private var pausedApplied = false
    private var pausedSince = 0L

    private val trigLock = Any()
    private var lastTrigger = -COOLDOWN_MS

    private val restartRunnable = Runnable { listenOnce() }

    private val watcher = object : Runnable {
        override fun run() {
            applyPause()
            evaluateMedia()
            mainHandler.postDelayed(this, 300L)
        }
    }

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            evaluateMedia()
        }
    }

    private fun prefs(): SharedPreferences = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    override fun onCreate() {
        super.onCreate()
        audioMgr = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        createChannels()
        val voice = prefs().getBoolean(KEY_VOICE, false)
        val notif = buildGuardNotification(voice)

        try {
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIF_GUARD, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_GUARD, notif)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            stopSelf()
            return START_NOT_STICKY
        }

        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Log.e(TAG, "RECORD_AUDIO not granted")
            stopSelf()
            return START_NOT_STICKY
        }

        acquireCpuLock()
        isRunning = true
        registerPlayback()
        restartDetectors()
        return START_STICKY
    }

    private fun registerPlayback() {
        if (playbackRegistered) return
        try {
            audioMgr.registerAudioPlaybackCallback(playbackCallback, mainHandler)
            playbackRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "playback callback registration failed", e)
        }
    }

    private fun unregisterPlayback() {
        if (!playbackRegistered) return
        try {
            audioMgr.unregisterAudioPlaybackCallback(playbackCallback)
        } catch (e: Exception) {
        }
        playbackRegistered = false
    }

    private fun callActive(): Boolean {
        val m = audioMgr.mode
        return m == AudioManager.MODE_IN_CALL ||
                m == AudioManager.MODE_IN_COMMUNICATION ||
                m == AudioManager.MODE_RINGTONE
    }

    private fun evaluateMedia() {
        val now = SystemClock.elapsedRealtime()
        val call = callActive()
        val music = audioMgr.isMusicActive
        callFlag = call
        musicFlag = music
        if (!call && !music) return
        if (!call && now < graceUntil) return
        lastBusyAt = now
        if (voiceActive && recognizer != null) {
            mainHandler.removeCallbacks(restartRunnable)
            resetRecognizer()
            scheduleVoiceRestart(700L)
        }
    }

    private fun canListenNow(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (callActive() || audioMgr.isMusicActive) {
            lastBusyAt = now
            return false
        }
        return now - lastBusyAt >= SILENCE_MS
    }

    private fun createChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_GUARD, "Jarvis Always-On Guard", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_ALERT, "Jarvis Wake Alerts", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun buildGuardNotification(voice: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 2,
            Intent(this, JarvisWakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val action = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Stop",
            stop
        ).build()
        val text = if (voice) "Listening for double-clap and \"Hey Jarvis\"" else "Listening for double-clap"
        return Notification.Builder(this, CH_GUARD)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Jarvis Always-On Guard")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(action)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    private fun acquireCpuLock() {
        try {
            if (cpuLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Jarvis:WakeGuard")
            lock.setReferenceCounted(false)
            lock.acquire()
            cpuLock = lock
        } catch (e: Exception) {
            Log.e(TAG, "wake lock failed", e)
        }
    }

    private fun restartDetectors() {
        stopDetectors()
        val threshold = when (prefs().getString(KEY_CLAP, "MEDIUM")) {
            "LOW" -> 20000
            "HIGH" -> 7000
            else -> 13000
        }
        startClapDetector(threshold)
        if (prefs().getBoolean(KEY_VOICE, false)) {
            startVoiceWake()
        }
        mainHandler.post(watcher)
    }

    private fun stopDetectors() {
        mainHandler.removeCallbacks(watcher)
        pausedApplied = false
        stopVoiceWake()
        stopClapDetector()
    }

    private fun applyPause() {
        val now = SystemClock.elapsedRealtime()
        if (isPausedForCommand) {
            if (!pausedApplied) {
                pausedApplied = true
                pausedSince = now
                mainHandler.removeCallbacks(restartRunnable)
                resetRecognizer()
            } else if (now - pausedSince > 25000L) {
                isPausedForCommand = false
            }
        } else if (pausedApplied) {
            pausedApplied = false
            if (voiceActive) scheduleVoiceRestart(RESTART_DELAY_MS)
        }
    }

    private fun startClapDetector(threshold: Int) {
        if (clapThread != null) return
        clapRunning = true
        val t = Thread({ clapLoop(threshold) }, "JarvisClapDetector")
        clapThread = t
        t.start()
    }

    private fun stopClapDetector() {
        clapRunning = false
        try {
            audioRecord?.stop()
        } catch (e: Exception) {
        }
        try {
            clapThread?.join(1000)
        } catch (e: Exception) {
        }
        clapThread = null
    }

    private fun clapLoop(threshold: Int) {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "Bad AudioRecord buffer size: $minBuf")
            return
        }
        val frameSize = 640
        val frameMs = 40
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf, frameSize * 2 * 8)
            )
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord create failed", e)
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord not initialized")
            rec.release()
            return
        }
        audioRecord = rec

        val frame = ShortArray(frameSize)
        var recording = false
        var noise = 300.0
        var prevOver = false
        var quietRun = 0
        var firstSet = false
        var firstAt = 0L
        var lastSpikeAt = 0L

        try {
            while (clapRunning) {
                if (isPausedForCommand) {
                    if (recording) {
                        try {
                            rec.stop()
                        } catch (e: Exception) {
                        }
                        recording = false
                    }
                    try {
                        Thread.sleep(120)
                    } catch (e: InterruptedException) {
                        break
                    }
                    continue
                }

                if (!recording) {
                    try {
                        rec.startRecording()
                        recording = true
                    } catch (e: Exception) {
                        try {
                            Thread.sleep(300)
                        } catch (ie: InterruptedException) {
                            break
                        }
                        continue
                    }
                    prevOver = false
                    quietRun = 0
                    firstSet = false
                }

                val n = rec.read(frame, 0, frameSize)
                if (n < 0) break
                if (n == 0) {
                    try {
                        Thread.sleep(20)
                    } catch (e: InterruptedException) {
                        break
                    }
                    continue
                }

                val eff = if (musicFlag) {
                    min((threshold * MUSIC_THRESHOLD_BOOST).toInt(), MAX_THRESHOLD)
                } else {
                    threshold
                }
                val quietLevel = eff * 0.4

                var peak = 0
                var sumSq = 0.0
                for (i in 0 until n) {
                    val v = abs(frame[i].toInt())
                    if (v > peak) peak = v
                    sumSq += v.toDouble() * v.toDouble()
                }
                val rms = sqrt(sumSq / n)
                val now = SystemClock.elapsedRealtime()

                val over = peak >= eff
                val loud = over && peak > noise * 4.0 && !callFlag

                if (callFlag) firstSet = false

                if (loud && !prevOver && now - lastSpikeAt >= 60) {
                    lastSpikeAt = now
                    if (firstSet) {
                        val dt = now - firstAt
                        if (dt >= 150) {
                            if (dt <= 700 && quietRun >= 60) {
                                firstSet = false
                                wakeUpJarvis("CLAP")
                            } else {
                                firstAt = now
                            }
                        }
                    } else {
                        firstSet = true
                        firstAt = now
                    }
                }
                prevOver = over

                if (firstSet && now - firstAt > 700) firstSet = false

                if (peak < quietLevel) {
                    quietRun += frameMs
                    if (!over) {
                        noise = noise * 0.99 + rms * 0.01
                        if (noise < 150.0) noise = 150.0
                    }
                } else {
                    quietRun = 0
                }

                try {
                    Thread.sleep(20)
                } catch (e: InterruptedException) {
                    break
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "clap loop error", e)
        } finally {
            try {
                rec.stop()
            } catch (e: Exception) {
            }
            try {
                rec.release()
            } catch (e: Exception) {
            }
            if (audioRecord === rec) audioRecord = null
        }
    }

    private val wakeWords = listOf("jarvis", "jarvas", "jarvus", "jarves", "travis")

    private fun startVoiceWake() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Log.w(TAG, "SpeechRecognizer not available on this device")
            return
        }
        voiceActive = true
        voiceErrors = 0
        muteBeep(true)
        mainHandler.post { listenOnce() }
    }

    private fun stopVoiceWake() {
        voiceActive = false
        mainHandler.removeCallbacks(restartRunnable)
        resetRecognizer()
        muteBeep(false)
    }

    private fun resetRecognizer() {
        try {
            recognizer?.cancel()
        } catch (e: Exception) {
        }
        try {
            recognizer?.destroy()
        } catch (e: Exception) {
        }
        recognizer = null
    }

    private fun scheduleVoiceRestart(delayMs: Long) {
        if (!voiceActive) return
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    private fun buildRecognizerIntent(): Intent {
        return Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
    }

    private fun listenOnce() {
        if (!voiceActive) return
        if (isPausedForCommand) {
            scheduleVoiceRestart(500L)
            return
        }
        if (!canListenNow()) {
            scheduleVoiceRestart(500L)
            return
        }
        try {
            val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
                it.setRecognitionListener(recListener)
                recognizer = it
            }
            graceUntil = SystemClock.elapsedRealtime() + 900L
            r.startListening(buildRecognizerIntent())
        } catch (e: Exception) {
            Log.e(TAG, "listenOnce failed", e)
            resetRecognizer()
            voiceErrors++
            scheduleVoiceRestart(max(RESTART_DELAY_MS, min(1000L * voiceErrors, 8000L)))
        }
    }

    private fun checkMatches(bundle: Bundle?): Boolean {
        val list = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return false
        for (s in list) {
            val text = s.lowercase()
            for (w in wakeWords) {
                if (text.contains(w)) {
                    wakeUpJarvis("VOICE")
                    try {
                        recognizer?.cancel()
                    } catch (e: Exception) {
                    }
                    scheduleVoiceRestart(COOLDOWN_MS + 500L)
                    return true
                }
            }
        }
        return false
    }

    private val recListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (voiceActive && !isPausedForCommand) checkMatches(partialResults)
        }

        override fun onResults(results: Bundle?) {
            if (!voiceActive) return
            voiceErrors = 0
            if (isPausedForCommand) return
            if (!checkMatches(results)) {
                scheduleVoiceRestart(RESTART_DELAY_MS)
            }
        }

        override fun onError(error: Int) {
            if (!voiceActive) return
            if (isPausedForCommand) return
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    Log.e(TAG, "Voice wake: missing microphone permission")
                    stopVoiceWake()
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    voiceErrors = 0
      scheduleVoiceRestart(RESTART_DELAY_MS)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    resetRecognizer()
                    scheduleVoiceRestart(RESTART_DELAY_MS)
                }
                else -> {
                    voiceErrors++
                    resetRecognizer()
                    scheduleVoiceRestart(max(RESTART_DELAY_MS, min(1000L * voiceErrors, 8000L)))
                }
            }
        }
    }

    private fun muteBeep(mute: Boolean) {
        if (mute == beepMuted) return
        try {
            if (mute) {
                notifWasMuted = audioMgr.isStreamMute(AudioManager.STREAM_NOTIFICATION)
                systemWasMuted = audioMgr.isStreamMute(AudioManager.STREAM_SYSTEM)
                if (!notifWasMuted) audioMgr.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
                if (!systemWasMuted) audioMgr.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)
            } else {
                if (!notifWasMuted) audioMgr.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
                if (!systemWasMuted) audioMgr.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
            }
            beepMuted = mute
        } catch (e: Exception) {
            Log.w(TAG, "muteBeep failed", e)
            beepMuted = mute
        }
    }

    fun wakeUpJarvis(source: String) {
        val now = SystemClock.elapsedRealtime()
        synchronized(trigLock) {
            if (now - lastTrigger < COOLDOWN_MS) return
            lastTrigger = now
        }
        Log.i(TAG, "Wake triggered by $source")
        mainHandler.post { doWake(source) }
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Jarvis:ScreenWake"
            )
            wl.acquire(4000L)
        } catch (e: Exception) {
            Log.e(TAG, "screen wake failed", e)
        }
    }

    private fun doWake(source: String) {
        wakeScreen()
        val launch = Intent(this, MainActivity::class.java)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            .putExtra(EXTRA_TRIGGER, source)
        var started = false
        try {
            startActivity(launch)
            started = true
        } catch (e: Exception) {
            Log.e(TAG, "startActivity failed", e)
        }
        if (!started || !Settings.canDrawOverlays(this)) {
            postFullScreenAlert(launch)
        }
    }

    private fun postFullScreenAlert(launch: Intent) {
        try {
            val pi = PendingIntent.getActivity(
                this, 7, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val n = Notification.Builder(this, CH_ALERT)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Jarvis")
                .setContentText("Tap to open Jarvis")
                .setCategory(Notification.CATEGORY_ALARM)
                .setFullScreenIntent(pi, true)
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ALERT, n)
            mainHandler.postDelayed({ nm.cancel(NOTIF_ALERT) }, 8000L)
        } catch (e: Exception) {
            Log.e(TAG, "full screen alert failed", e)
        }
    }

    override fun onDestroy() {
        isRunning = false
        isPausedForCommand = false
        unregisterPlayback()
        stopDetectors()
        try {
            cpuLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
        }
        cpuLock = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}             
