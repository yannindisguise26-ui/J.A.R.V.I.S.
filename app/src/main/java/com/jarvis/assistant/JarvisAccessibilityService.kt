package com.jarvis.assistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class JarvisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: JarvisAccessibilityService? = null

        fun isEnabled(): Boolean = instance != null
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pendingTarget: String? = null
    private var pendingQuery: String = ""
    private var autoPlayArmed = false
    private val expireRunnable = Runnable { clearPendingAutoPlay() }
    private val attemptRunnable = Runnable { attemptAutoPlay() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onInterrupt() {}

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val target = pendingTarget ?: return
        if (event == null) return
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != expectedPackage(target)) return
        if (autoPlayArmed) return
        autoPlayArmed = true
        handler.postDelayed(attemptRunnable, 1200L)
    }

    private fun expectedPackage(target: String): String {
        return if (target.contains("spotify")) "com.spotify.music" else "com.google.android.youtube"
    }

    fun scheduleAutoPlay(target: String, query: String) {
        handler.removeCallbacks(expireRunnable)
        handler.removeCallbacks(attemptRunnable)
        pendingTarget = target.lowercase()
        pendingQuery = query
        autoPlayArmed = false
        handler.postDelayed(expireRunnable, 6000L)
    }

    private fun clearPendingAutoPlay() {
        handler.removeCallbacks(expireRunnable)
        handler.removeCallbacks(attemptRunnable)
        pendingTarget = null
        pendingQuery = ""
        autoPlayArmed = false
    }

    private fun attemptAutoPlay() {
        autoPlayArmed = false
        val target = pendingTarget ?: return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() != expectedPackage(target)) return
        var done = false
        val query = pendingQuery.trim()
        if (query.isNotEmpty()) {
            val matches = root.findAccessibilityNodeInfosByText(query)
            if (matches != null) {
                for (m in matches) {
                    if (clickNodeOrParent(m)) {
                        done = true
                        break
                    }
                }
            }
        }
        if (!done) {
            val keywords = listOf("play", "song", "track", "video")
            val node = findNode(root, 0) { n ->
                n.isClickable && keywords.any { labelOf(n).contains(it) }
            }
            if (node != null) done = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        if (!done) {
            val skip = listOf("home", "search", "library", "premium", "create", "explore", "shorts", "subscriptions", "cancel", "clear", "you")
            val node = findNode(root, 0) { n ->
                val label = labelOf(n).trim()
                n.isClickable && label.length > 3 && skip.none { label == it }
            }
            if (node != null) done = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        if (done) clearPendingAutoPlay()
    }

    fun toggleQuickSetting(tileKeywords: List<String>, desiredState: Boolean?, autoConfirmStart: Boolean = false) {
        performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        handler.postDelayed({ runToggle(tileKeywords, desiredState, autoConfirmStart) }, 650L)
    }

    private fun runToggle(tileKeywords: List<String>, desiredState: Boolean?, autoConfirmStart: Boolean) {
        val root = rootInActiveWindow
        var clicked = false
        if (root != null) {
            val keywords = tileKeywords.map { it.lowercase() }
            val tile = findTile(root, keywords, 0)
            if (tile != null) {
                val current = readState(tile)
                if (desiredState == null || current == null || current != desiredState) {
                    clicked = tile.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
            }
        }
        if (autoConfirmStart && clicked) {
            handler.postDelayed({ confirmStart() }, 800L)
        } else {
            handler.postDelayed({ collapsePanel() }, 500L)
        }
    }

    private fun findTile(node: AccessibilityNodeInfo?, keywords: List<String>, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 40) return null
        val label = labelOf(node)
        if (label.isNotBlank() && keywords.any { label.contains(it) }) {
            val clickable = clickableSelfOrAncestor(node)
            if (clickable != null) return clickable
        }
        for (i in 0 until node.childCount) {
            val found = findTile(node.getChild(i), keywords, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun clickableSelfOrAncestor(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 8) {
            if (current.isClickable) return current
            current = current.parent
            depth++
        }
        return null
    }

    private fun readState(tile: AccessibilityNodeInfo): Boolean? {
        if (tile.isCheckable) return tile.isChecked
        if (Build.VERSION.SDK_INT >= 30) {
            val fromState = parseState(tile.stateDescription?.toString())
            if (fromState != null) return fromState
        }
        val fromDesc = parseState(tile.contentDescription?.toString())
        if (fromDesc != null) return fromDesc
        val fromText = parseState(tile.text?.toString())
        if (fromText != null) return fromText
        for (i in 0 until tile.childCount) {
            val child = tile.getChild(i) ?: continue
            if (child.isCheckable) return child.isChecked
            if (Build.VERSION.SDK_INT >= 30) {
                val cs = parseState(child.stateDescription?.toString())
                if (cs != null) return cs
            }
            val cd = parseState(child.contentDescription?.toString())
            if (cd != null) return cd
            val ct = parseState(child.text?.toString())
            if (ct != null) return ct
        }
        return null
    }

    private fun parseState(raw: String?): Boolean? {
        if (raw == null) return null
        val tokens = raw.lowercase().split(Regex("[^a-z]+")).filter { it.isNotEmpty() }
        if (tokens.contains("off") || tokens.contains("disconnected") || tokens.contains("inactive")) return false
        if (tokens.contains("on") || tokens.contains("connected") || tokens.contains("active")) return true
        return null
    }

    private fun confirmStart() {
        val root = rootInActiveWindow
        if (root != null) {
            val order = listOf("start recording", "start now", "start")
            for (kw in order) {
                val node = findNode(root, 0) { n ->
                    labelOf(n).contains(kw) && clickableSelfOrAncestor(n) != null
                }
                if (node != null) {
                    val target = clickableSelfOrAncestor(node)
                    if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                }
            }
        }
    }

    private fun collapsePanel() {
        if (Build.VERSION.SDK_INT >= 31) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
        } else {
            performGlobalAction(GLOBAL_ACTION_BACK)
        }
    }

    fun takeScreenshot(): Boolean {
        return if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT) else false
    }

    fun lockScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) else false
    }

    fun pressBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun pressHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun openNotifications(): Boolean = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)

    fun openQuickSettings(): Boolean = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)

    fun clickByText(targetText: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val needle = targetText.trim()
        if (needle.isEmpty()) return false
        val matches = root.findAccessibilityNodeInfosByText(needle)
        if (matches != null) {
            for (m in matches) {
                if (clickNodeOrParent(m)) return true
            }
        }
        val lower = needle.lowercase()
        val node = findNode(root, 0) { n -> labelOf(n).contains(lower) && clickableSelfOrAncestor(n) != null }
        if (node != null) return clickNodeOrParent(node)
        return false
    }

    fun scrollScreen(direction: String): Boolean {
        if (Build.VERSION.SDK_INT < 24) return false
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()
        val down = direction.equals("down", ignoreCase = true)
        val x = w / 2f
        val startY = if (down) h * 0.72f else h * 0.28f
        val endY = if (down) h * 0.28f else h * 0.72f
        val path = Path()
        path.moveTo(x, startY)
        path.lineTo(x, endY)
        val stroke = GestureDescription.StrokeDescription(path, 0L, 350L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        val target = clickableSelfOrAncestor(node) ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun labelOf(node: AccessibilityNodeInfo): String {
        val t = node.text?.toString() ?: ""
        val d = node.contentDescription?.toString() ?: ""
        return (t + " " + d).lowercase()
    }

    private fun findNode(
        node: AccessibilityNodeInfo?,
        depth: Int,
        predicate: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        if (node == null || depth > 40) return null
        if (predicate(node)) return node
        for (i in 0 until node.childCount) {
            val found = findNode(node.getChild(i), depth + 1, predicate)
            if (found != null) return found
        }
        return null
    }
}
