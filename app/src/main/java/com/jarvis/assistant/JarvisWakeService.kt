package com.jarvis.assistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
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
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlin.math.abs

class JarvisWakeService : Service() {

    companion object {
        @Volatile
        var isRunning = false

        @Volatile
        var isPausedForCommand = false

        private const val CHANNEL_ID = "jarvis_wake_guard"
        private const val NOTIFICATION_ID = 4101
        private const val SAMPLE_RATE = 16000
    }

    private val handler = Handler(Looper.getMainLooper())
    private var audioManager: AudioManager? = null
    private var recognizer: SpeechRecognizer? = null
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var clapThread: Thread? = null

    @Volatile
    private var clapRunning = false

    @Volatile
    private var lastActiveTs = 0L

    @Volatile
    private var wakeTriggeredAt = 0L

    private val restartRunnable = Runnable { tryStartRecognizer() }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val now = SystemClock.elapsedRealtime()
            if (!isPausedForCommand) {
                wakeTriggeredAt = 0L
            } else if (wakeTriggeredAt != 0L && now - wakeTriggeredAt > 25000L) {
                isPausedForCommand = false
                wakeTriggeredAt = 0L
            }
            if (isMediaOrCallActive()) {
                lastActiveTs = now
                if (recognizer != null) destroyRecognizer()
            } else if (!isPausedForCommand && recognizer == null && now - lastActiveTs >= 2000L) {
                tryStartRecognizer()
            }
            handler.postDelayed(this, 1000L)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onError(error: Int) {
            destroyRecognizer()
            scheduleRestart()
        }

        override fun onResults(results: Bundle?) {
            if (containsWake(results)) {
                triggerWake()
            } else {
                destroyRecognizer()
                scheduleRestart()
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (containsWake(partialResults)) triggerWake()
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!startInForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (isRunning) return START_STICKY
        isRunning = true
        isPausedForCommand = false
        lastActiveTs = 0L
        registerPlaybackCallback()
        startClapDetector()
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
        handler.postDelayed(restartRunnable, 300L)
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        clapRunning = false
        handler.removeCallbacksAndMessages(null)
        if (Build.VERSION.SDK_INT >= 26) {
            val cb = playbackCallback
            val am = audioManager
            if (cb != null && am != null) {
                try {
                    am.unregisterAudioPlaybackCallback(cb)
                } catch (e: Exception) {
                }
            }
        }
        playbackCallback = null
        clapThread?.interrupt()
        clapThread = null
        destroyRecognizer()
        try {
            val wl = wakeLock
            if (wl != null && wl.isHeld) wl.release()
        } catch (e: Exception) {
        }
        wakeLock = null
        isPausedForCommand = false
        super.onDestroy()
    }

    private fun hasMicPermission(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(CHANNEL_ID, "J.A.R.V.I.S. Wake Guard", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            nm.createNotificationChannel(ch)
        }
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        if (Build.VERSION.SDK_INT < 26) builder.setPriority(Notification.PRIORITY_LOW)
        val piFlags = if (Build.VERSION.SDK_INT >= 23) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), piFlags)
        builder.setContentTitle("J.A.R.V.I.S. Wake Guard Active")
        builder.setContentText("Say \"Hey Jarvis\" or double-clap")
        builder.setSmallIcon(android.R.drawable.ic_btn_speak_now)
        builder.setOngoing(true)
        builder.setContentIntent(pi)
        return builder.build()
    }

    private fun startInForeground(): Boolean {
        return try {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, n)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun isMediaOrCallActive(): Boolean {
        val am = audioManager ?: return false
        val mode = am.mode
        return am.isMusicActive || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun isCallActive(): Boolean {
        val am = audioManager ?: return false
        val mode = am.mode
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION
    }

    private fun isMusicPlaying(): Boolean {
        val am = audioManager ?: return false
        return am.isMusicActive
    }

    private fun registerPlaybackCallback() {
        if (Build.VERSION.SDK_INT < 26) return
        val am = audioManager ?: return
        if (playbackCallback != null) return
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
                evaluateMediaState()
            }
        }
        playbackCallback = cb
        am.registerAudioPlaybackCallback(cb, handler)
    }

    private fun evaluateMediaState() {
        handler.removeCallbacks(restartRunnable)
        if (isMediaOrCallActive()) {
            lastActiveTs = SystemClock.elapsedRealtime()
            destroyRecognizer()
        } else {
            handler.postDelayed(restartRunnable, 2000L)
        }
    }

    private fun scheduleRestart() {
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, 1200L)
    }

    private fun tryStartRecognizer() {
        if (!isRunning || isPausedForCommand || recognizer != null) return
        if (!hasMicPermission()) return
        if (isMediaOrCallActive()) {
            lastActiveTs = SystemClock.elapsedRealtime()
            return
        }
        if (SystemClock.elapsedRealtime() - lastActiveTs < 2000L) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        try {
            val r = SpeechRecognizer.createSpeechRecognizer(this)
            r.setRecognitionListener(listener)
            recognizer = r
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
            r.startListening(intent)
        } catch (e: Exception) {
            destroyRecognizer()
            scheduleRestart()
        }
    }

    private fun destroyRecognizer() {
        val r = recognizer
        recognizer = null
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

    private fun containsWake(bundle: Bundle?): Boolean {
        val list = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return false
        for (s in list) {
            val t = s.lowercase()
            if (t.contains("hey jarvis") || t.contains("jarvis")) return true
        }
        return false
    }

    private fun triggerWake() {
        synchronized(this) {
            if (isPausedForCommand) return
            isPausedForCommand = true
        }
        wakeTriggeredAt = SystemClock.elapsedRealtime()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            performHandoff()
        } else {
            handler.post { performHandoff() }
        }
    }

    @Suppress("DEPRECATION")
    private fun performHandoff() {
        handler.removeCallbacks(restartRunnable)
        destroyRecognizer()
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val wl = pm.newWakeLock(
                PowerManager.FULL_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "jarvis:wakehandoff"
            )
            wl.setReferenceCounted(false)
            wl.acquire(3000L)
            wakeLock = wl
        } catch (e: Exception) {
        }
        try {
            val i = Intent(this, MainActivity::class.java)
            i.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            i.putExtra("WAKE_TRIGGER", true)
            startActivity(i)
        } catch (e: Exception) {
            isPausedForCommand = false
        }
    }

    private fun startClapDetector() {
        if (clapThread != null || !hasMicPermission()) return
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return
        val record: AudioRecord = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf * 2, 8192)
            )
        } catch (e: Exception) {
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return
        }
        clapRunning = true
        val t = Thread { runClapLoop(record) }
        t.name = "jarvis-clap"
        clapThread = t
        t.start()
    }

    private fun runClapLoop(record: AudioRecord) {
        val buffer = ShortArray(1024)
        var recording = false
        var lastClapAt = 0L
        try {
            while (clapRunning) {
                val blocked = isPausedForCommand || isCallActive()
                if (blocked) {
                    if (recording) {
                        try {
                            record.stop()
                        } catch (e: Exception) {
                        }
                        recording = false
                    }
                    lastClapAt = 0L
                    Thread.sleep(50)
                    continue
                }
                if (!recording) {
                    try {
                        record.startRecording()
                        recording = true
                    } catch (e: Exception) {
                        Thread.sleep(200)
                        continue
                    }
                }
                val n = record.read(buffer, 0, buffer.size)
                if (n > 0) {
                    var peak = 0
                    var sum = 0L
                    for (i in 0 until n) {
                        val v = abs(buffer[i].toInt())
                        sum += v
                        if (v > peak) peak = v
                    }
                    val avg = sum / n
                    val threshold = if (isMusicPlaying()) 20000 else 9000
                    if (peak > threshold && peak > avg * 5) {
                        val now = SystemClock.elapsedRealtime()
                        val gap = now - lastClapAt
                        if (lastClapAt != 0L && gap in 150L..750L) {
                            lastClapAt = 0L
                            triggerWake()
                        } else if (lastClapAt == 0L || gap > 150L) {
                            lastClapAt = now
                        }
                    }
                }
                Thread.sleep(20)
            }
        } catch (e: InterruptedException) {
        } catch (e: Exception) {
        } finally {
            try {
                record.stop()
            } catch (e: Exception) {
            }
            try {
                record.release()
            } catch (e: Exception) {
            }
        }
    }
}
