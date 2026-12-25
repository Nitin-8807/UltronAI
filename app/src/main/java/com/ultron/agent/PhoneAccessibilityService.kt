package com.ultron.agent
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

class PhoneAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile var instance: PhoneAccessibilityService? = null
            private set
    }
    private var nodeCache: Map<Int, AccessibilityNodeInfo> = emptyMap()

    override fun onServiceConnected() { super.onServiceConnected(); instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onDestroy() { instance = null; nodeCache = emptyMap(); super.onDestroy() }

    fun screenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    fun dumpScreen(): String {
        val root = rootInActiveWindow ?: return "NO_ACTIVE_WINDOW"
        val map = mutableMapOf<Int, AccessibilityNodeInfo>()
        val lines = mutableListOf<String>()
        var nextId = 1

        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || nextId > 80 || !n.isVisibleToUser) return
            val t = n.text?.toString()?.trim().orEmpty().take(50)
            val d = n.contentDescription?.toString()?.trim().orEmpty().take(50)
            if (t.isNotEmpty() || d.isNotEmpty() || n.isClickable || n.isEditable || n.isScrollable) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (!r.isEmpty && r.width() > 8 && r.height() > 8) {
                    val id = nextId++; map[id] = n
                    val f = buildString { if (n.isClickable) append("C"); if (n.isEditable) append("E"); if (n.isScrollable) append("S") }
                    val c = n.className?.toString()?.substringAfterLast('.') ?: "View"
                    val l = listOf(t, d).filter { it.isNotBlank() }.joinToString(" | ")
                    lines.add("[$id]($c${if (f.isNotEmpty()) ":$f" else ""})\"$l\"@(${r.centerX()},${r.centerY()})")
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root); nodeCache = map
        val (w, h) = screenSize()
        return buildString {
            appendLine("SCREEN_SIZE: ${w}x${h} | ACTIVE_PACKAGE: ${root.packageName ?: "unknown"}")
            if (lines.isEmpty()) appendLine("(No readable UI nodes)") else lines.forEach { appendLine(it) }
        }
    }

    /** Skydive-style live screenshot capture (Android 11+ / API 30+). */
    suspend fun captureScreenshotBase64(): String? = withTimeoutOrNull(2800L) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withTimeoutOrNull null
        suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(res: ScreenshotResult) {
                        var b64: String? = null
                        try {
                            val hb = res.hardwareBuffer
                            val cs = res.colorSpace
                            val hw = Bitmap.wrapHardwareBuffer(hb, cs)
                            val sw = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle(); hb.close()
                            if (sw != null) {
                                val maxW = 576
                                val scaled = if (sw.width > maxW) {
                                    val nh = (sw.height * maxW / sw.width).coerceAtLeast(1)
                                    Bitmap.createScaledBitmap(sw, maxW, nh, true).also { sw.recycle() }
                                } else sw
                                val bos = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, 60, bos)
                                scaled.recycle()
                                b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                            }
                        } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(b64)
                    }
                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                })
            } catch (_: Exception) {
                if (cont.isActive) cont.resume(null)
            }
        }
    }

    fun clickNode(nodeId: Int): Boolean {
        var t: AccessibilityNodeInfo? = nodeCache[nodeId] ?: return false
        while (t != null && !t.isClickable) t = t.parent
        return t?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    fun typeInNode(nodeId: Int?, text: String, pressEnter: Boolean): Boolean {
        val t = if (nodeId != null) nodeCache[nodeId] else rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (t == null) return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        val ok = t.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && pressEnter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            t.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return ok
    }

    suspend fun tap(x: Float, y: Float): Boolean = suspendCancellableCoroutine { cont ->
        val p = Path().apply { moveTo(x, y) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 80)).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gd: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(gd: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }

    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long = 340): Boolean = suspendCancellableCoroutine { cont ->
        val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, ms)).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gd: GestureDescription?) { if (cont.isActive) cont.resume(true) }
            override fun onCancelled(gd: GestureDescription?) { if (cont.isActive) cont.resume(false) }
        }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }

    fun goBack() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun goHome() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun openRecents() = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun openNotifications() = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun openQuickSettings() = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
}