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
    private var cpuLock: PowerManager.WakeLock? = null

    // Clap detector
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var clapRunning = false
    private var clapThread: Thread? = null

    // Voice wake
    private var recognizer: SpeechRecognizer? = null
    private var voiceActive = false
    private var voiceErrors = 0
    private var beepMuted = false
    private var notifWasMuted = false
    private var systemWasMuted = false

    // Cooldown
    private val trigLock = Any()
    private var lastTrigger = -COOLDOWN_MS

    private val restartRunnable = Runnable { listenOnce() }

    private fun prefs(): SharedPreferences = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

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
        restartDetectors()
        return START_STICKY
    }

    // ------------------------------------------------------------------
    // Setup helpers
    // ------------------------------------------------------------------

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
    }

    private fun stopDetectors() {
        stopVoiceWake()
        stopClapDetector()
    }

    // ------------------------------------------------------------------
    // Double-clap detector (AudioRecord, 16 kHz mono PCM16)
    // ------------------------------------------------------------------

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
            // ignore
        }
        try {
            clapThread?.join(1000)
        } catch (e: Exception) {
            // ignore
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
        val frameSize = 320 // 20 ms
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
        try {
            rec.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "startRecording failed", e)
            rec.release()
            audioRecord = null
            return
        }

        val frame = ShortArray(frameSize)
        var noise = 300.0
        var prevOver = false
        var quietRun = 0
        var firstSet = false
        var firstAt = 0L
        var lastSpikeAt = 0L
        val quietLevel = threshold * 0.4

        try {
            while (clapRunning) {
                val n = rec.read(frame, 0, frameSize)
                if (n < 0) break
                if (n == 0) continue

                var peak = 0
                var sumSq = 0.0
                for (i in 0 until n) {
                    val v = abs(frame[i].toInt())
                    if (v > peak) peak = v
                    sumSq += v.toDouble() * v.toDouble()
                }
                val rms = sqrt(sumSq / n)
                val now = SystemClock.elapsedRealtime()

                val over = peak >= threshold
                val loud = over && peak > noise * 4.0

                if (loud && !prevOver) {
                    if (now - lastSpikeAt >= 60) {
                        lastSpikeAt = now
                        if (firstSet) {
                            val dt = now - firstAt
                            if (dt < 150) {
                                // echo of the same clap, ignore
                            } else if (dt <= 700) {
                                if (quietRun >= 60) {
                                    firstSet = false
                                    wakeUpJarvis("CLAP")
                                } else {
                                    // no quiet gap between spikes: treat as a new first clap
                                    firstAt = now
                                }
                            } else {
                                firstAt = now
                            }
                        } else {
                            firstSet = true
                            firstAt = now
                        }
                    }
                }
                prevOver = over

                if (firstSet && now - firstAt > 700) firstSet = false

                if (peak < quietLevel) {
                    quietRun += 20
                    if (!over) {
                        noise = noise * 0.99 + rms * 0.01
                        if (noise < 150.0) noise = 150.0
                    }
                } else {
                    quietRun = 0
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "clap loop error", e)
        } finally {
            try {
                rec.stop()
            } catch (e: Exception) {
                // ignore
            }
            try {
                rec.release()
            } catch (e: Exception) {
                // ignore
            }
            if (audioRecord === rec) audioRecord = null
        }
    }

    // ------------------------------------------------------------------
    // Voice wake: Android SpeechRecognizer on the main looper
    // ------------------------------------------------------------------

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
            // ignore
        }
        try {
            recognizer?.destroy()
        } catch (e: Exception) {
            // ignore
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
        try {
            val r = recognizer ?: SpeechRecognizer.createSpeechRecognizer(this).also {
                it.setRecognitionListener(recListener)
                recognizer = it
            }
            r.startListening(buildRecognizerIntent())
        } catch (e: Exception) {
            Log.e(TAG, "listenOnce failed", e)
            resetRecognizer()
            voiceErrors++
            scheduleVoiceRestart(min(1000L * voiceErrors, 8000L))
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
                        // ignore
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
            if (voiceActive) checkMatches(partialResults)
        }

        override fun onResults(results: Bundle?) {
            if (!voiceActive) return
            voiceErrors = 0
            if (!checkMatches(results)) {
                scheduleVoiceRestart(200L)
            }
        }

        override fun onError(error: Int) {
            if (!voiceActive) return
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    Log.e(TAG, "Voice wake: missing microphone permission")
                    stopVoiceWake()
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    voiceErrors = 0
                    scheduleVoiceRestart(250L)
                }
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                    resetRecognizer()
                    scheduleVoiceRestart(1500L)
                }
                else -> {
                    voiceErrors++
                    resetRecognizer()
                    scheduleVoiceRestart(min(1000L * voiceErrors, 8000L))
                }
            }
        }
    }

    /** Silences the recognizer start/stop beeps by muting the notification and system streams. */
    private fun muteBeep(mute: Boolean) {
        if (mute == beepMuted) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (mute) {
                notifWasMuted = am.isStreamMute(AudioManager.STREAM_NOTIFICATION)
                systemWasMuted = am.isStreamMute(AudioManager.STREAM_SYSTEM)
                if (!notifWasMuted) am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_MUTE, 0)
                if (!systemWasMuted) am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_MUTE, 0)
            } else {
                if (!notifWasMuted) am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, AudioManager.ADJUST_UNMUTE, 0)
                if (!systemWasMuted) am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, AudioManager.ADJUST_UNMUTE, 0)
            }
            beepMuted = mute
        } catch (e: Exception) {
            Log.w(TAG, "muteBeep failed", e)
            beepMuted = mute
        }
    }

    // ------------------------------------------------------------------
    // Wake-up action
    // ------------------------------------------------------------------

    /** source is "VOICE" or "CLAP". Ignores triggers within 3 seconds of the previous one. */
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
        // Without the overlay permission Android may silently block a background launch,
        // so also post a full-screen notification as a fallback.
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
        stopDetectors()
        try {
            cpuLock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
            // ignore
        }
        cpuLock = null
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
    
