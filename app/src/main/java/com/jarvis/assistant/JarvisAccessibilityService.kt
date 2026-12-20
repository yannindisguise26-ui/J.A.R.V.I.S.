package com.jarvis.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale

class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null

        const val SPOTIFY = "com.spotify.music"
        const val YOUTUBE = "com.google.android.youtube"
        private const val ATTEMPT_DELAY_MS = 1500L
        private const val TIMEOUT_MS = 6000L
        private val BAD_WORDS = listOf(
            "pause", "playlist", "playing", "next", "queue", "want to play", "previous"
        )

        fun isEnabled(): Boolean = instance != null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pendingPkg: String? = null
    private var pendingQuery = ""
    private var pendingDeadline = 0L
    private var attemptQueued = false

    private val timeoutRunnable = Runnable { clearPending() }

    private val attemptRunnable = Runnable {
        attemptQueued = false
        val pkg = pendingPkg
        if (pkg != null) {
            if (SystemClock.elapsedRealtime() > pendingDeadline) {
                clearPending()
            } else if (tryAutoPlay(pkg)) {
                clearPending()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = pendingPkg ?: return
        val e = event ?: return
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            e.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        ) return
        if (e.packageName?.toString() != pkg) return
        if (attemptQueued) return
        attemptQueued = true
        handler.postDelayed(attemptRunnable, ATTEMPT_DELAY_MS)
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearPending()
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearPending()
        instance = null
        super.onDestroy()
    }

    fun scheduleAutoPlay(target: String, query: String) {
        val key = target.trim().lowercase(Locale.ROOT)
        val pkg = when {
            key.contains("spotify") -> SPOTIFY
            key.contains("youtube") -> YOUTUBE
            else -> return
        }
        clearPending()
        pendingPkg = pkg
        pendingQuery = query.trim().lowercase(Locale.ROOT)
        pendingDeadline = SystemClock.elapsedRealtime() + TIMEOUT_MS
        handler.postDelayed(timeoutRunnable, TIMEOUT_MS)
    }

    private fun clearPending() {
        pendingPkg = null
        pendingQuery = ""
        attemptQueued = false
        handler.removeCallbacks(attemptRunnable)
        handler.removeCallbacks(timeoutRunnable)
    }

    private fun labelOf(n: AccessibilityNodeInfo): String {
        val text = n.text?.toString() ?: ""
        val desc = n.contentDescription?.toString() ?: ""
        return (text + " " + desc).trim().lowercase(Locale.ROOT)
    }

    private fun collectNodes(root: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.addLast(root)
        while (queue.isNotEmpty() && out.size < 600) {
            val n = queue.removeFirst()
            out.add(n)
            for (i in 0 until n.childCount) {
                val c = n.getChild(i)
                if (c != null) queue.addLast(c)
            }
        }
        return out
    }

    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur.isClickable && cur.isEnabled) {
                if (cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun isPlayNode(n: AccessibilityNodeInfo): Boolean {
        if (n.isEditable) return false
        val label = labelOf(n)
        if (label.isEmpty() || !label.contains("play")) return false
        for (bad in BAD_WORDS) {
            if (label.contains(bad)) return false
        }
        return true
    }

    private fun matchesQuery(n: AccessibilityNodeInfo, q: String): Boolean {
        if (n.isEditable) return false
        val label = labelOf(n)
        if (label.isEmpty()) return false
        if (label.contains(q)) return true
        val words = q.split(" ").filter { it.length >= 3 }
        if (words.isEmpty()) return false
        for (w in words) {
            if (!label.contains(w)) return false
        }
        return true
    }

    private fun tryAutoPlay(pkg: String): Boolean {
        val root = rootInActiveWindow ?: return false
        if (root.packageName?.toString() != pkg) return false
        val nodes = collectNodes(root)
        for (n in nodes) {
            if (isPlayNode(n) && clickNode(n)) return true
        }
        val q = pendingQuery
        if (q.isNotEmpty()) {
            for (n in nodes) {
                if (matchesQuery(n, q) && clickNode(n)) return true
            }
        }
        return false
    }

    fun clickByText(targetText: String): Boolean {
        val target = targetText.trim()
        if (target.isEmpty()) return false
        val root = rootInActiveWindow ?: return false
        val hits = root.findAccessibilityNodeInfosByText(target)
        if (hits != null) {
            for (h in hits) {
                if (clickNode(h)) return true
            }
        }
        val lower = target.lowercase(Locale.ROOT)
        for (n in collectNodes(root)) {
            if (!n.isEditable && labelOf(n).contains(lower) && clickNode(n)) return true
        }
        return false
    }

    fun scrollScreen(direction: String): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val down = direction.trim().lowercase(Locale.ROOT) == "down"
        val startY = if (down) h * 0.72f else h * 0.28f
        val endY = if (down) h * 0.28f else h * 0.72f
        val path = Path()
        path.moveTo(w / 2f, startY)
        path.lineTo(w / 2f, endY)
        val stroke = GestureDescription.StrokeDescription(path, 0L, 350L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
}
