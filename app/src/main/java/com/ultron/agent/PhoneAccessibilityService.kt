package com.ultron.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

class PhoneAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PhoneAccessibilityService? = null
            private set
    }

    private var nodeCache: Map<Int, AccessibilityNodeInfo> = emptyMap()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        instance = null
        nodeCache = emptyMap()
        super.onDestroy()
    }

    fun screenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    fun dumpScreen(): String {
        val root = rootInActiveWindow ?: return "NO_ACTIVE_WINDOW"
        val map = mutableMapOf<Int, AccessibilityNodeInfo>()
        val lines = mutableListOf<String>()
        var nextId = 1

        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || nextId > 80) return
            if (!node.isVisibleToUser) return

            val text = node.text?.toString()?.trim().orEmpty().take(50)
            val desc = node.contentDescription?.toString()?.trim().orEmpty().take(50)
            val interesting = text.isNotEmpty() || desc.isNotEmpty() ||
                node.isClickable || node.isEditable || node.isScrollable

            if (interesting) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (!rect.isEmpty && rect.width() > 8 && rect.height() > 8) {
                    val id = nextId++
                    map[id] = node
                    val flags = buildString {
                        if (node.isClickable) append("C")
                        if (node.isEditable) append("E")
                        if (node.isScrollable) append("S")
                    }
                    val cls = node.className?.toString()?.substringAfterLast('.') ?: "View"
                    val label = listOf(text, desc).filter { it.isNotBlank() }.joinToString(" | ")
                    lines.add("[$id]($cls${if (flags.isNotEmpty()) ":$flags" else ""})\"$label\"@(${rect.centerX()},${rect.centerY()})")
                }
            }
            for (i in 0 until node.childCount) {
                walk(node.getChild(i))
            }
        }

        walk(root)
        nodeCache = map

        val pkg = root.packageName?.toString() ?: "unknown"
        val (w, h) = screenSize()
        return buildString {
            appendLine("SCREEN_SIZE: ${w}x${h}")
            appendLine("ACTIVE_PACKAGE: $pkg")
            if (lines.isEmpty()) {
                appendLine("(No readable UI nodes)")
            } else {
                lines.forEach { appendLine(it) }
            }
        }
    }

    fun clickNode(nodeId: Int): Boolean {
        var target: AccessibilityNodeInfo? = nodeCache[nodeId] ?: return false
        while (target != null && !target.isClickable) {
            target = target.parent
        }
        return target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    fun typeInNode(nodeId: Int?, text: String, pressEnter: Boolean): Boolean {
        val target = if (nodeId != null) {
            nodeCache[nodeId]
        } else {
            rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } ?: return false

        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val typed = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (typed && pressEnter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return typed
    }

    suspend fun tap(x: Float, y: Float): Boolean = suspendCancellableCoroutine { cont ->
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 80)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val ok = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gd: GestureDescription?) {
                if (cont.isActive) cont.resume(true)
            }
            override fun onCancelled(gd: GestureDescription?) {
                if (cont.isActive) cont.resume(false)
            }
        }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 350): Boolean =
        suspendCancellableCoroutine { cont ->
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gd: GestureDescription?) {
                    if (cont.isActive) cont.resume(true)
                }
                override fun onCancelled(gd: GestureDescription?) {
                    if (cont.isActive) cont.resume(false)
                }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }

    fun goBack() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun goHome() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun openRecents() = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun openNotifications() = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
}