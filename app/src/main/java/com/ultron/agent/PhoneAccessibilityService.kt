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
    companion object { @Volatile var instance: PhoneAccessibilityService? = null; private set }
    private var nodeCache: Map<Int, AccessibilityNodeInfo> = emptyMap()
    private var centerCache: Map<Int, Pair<Int, Int>> = emptyMap()

    override fun onServiceConnected() { super.onServiceConnected(); instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onDestroy() { instance = null; nodeCache = emptyMap(); centerCache = emptyMap(); super.onDestroy() }

    fun screenSize(): Pair<Int, Int> = resources.displayMetrics.let { it.widthPixels to it.heightPixels }
    fun nodeCenter(id: Int): Pair<Int, Int>? = centerCache[id]

    fun dumpScreen(): String {
        val root = rootInActiveWindow ?: return "NO_ACTIVE_WINDOW"
        val map = mutableMapOf<Int, AccessibilityNodeInfo>()
        val centers = mutableMapOf<Int, Pair<Int, Int>>()
        val lines = mutableListOf<String>()
        var nextId = 1
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || nextId > 75 || !n.isVisibleToUser) return
            val t = n.text?.toString()?.trim().orEmpty().take(48)
            val d = n.contentDescription?.toString()?.trim().orEmpty().take(48)
            if (t.isNotEmpty() || d.isNotEmpty() || n.isClickable || n.isEditable || n.isScrollable) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (!r.isEmpty && r.width() > 8 && r.height() > 8) {
                    val id = nextId++; map[id] = n; centers[id] = r.centerX() to r.centerY()
                    val f = buildString { if (n.isClickable) append("C"); if (n.isEditable) append("E"); if (n.isScrollable) append("S") }
                    val c = n.className?.toString()?.substringAfterLast('.') ?: "View"
                    val l = listOf(t, d).filter { it.isNotBlank() }.joinToString("|")
                    lines.add("[$id]($c${if (f.isNotEmpty()) ":$f" else ""})\"$l\"@(${r.centerX()},${r.centerY()})")
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root); nodeCache = map; centerCache = centers
        val (w, h) = screenSize()
        return buildString {
            appendLine("${w}x${h} PKG:${root.packageName ?: "?"}")
            if (lines.isEmpty()) appendLine("(No readable UI nodes)") else lines.forEach { appendLine(it) }
        }
    }

    suspend fun captureScreenshotBase64(): String? = withTimeoutOrNull(2600L) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return@withTimeoutOrNull null
        suspendCancellableCoroutine { cont ->
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(res: ScreenshotResult) {
                        var b64: String? = null
                        try {
                            val hb = res.hardwareBuffer; val hw = Bitmap.wrapHardwareBuffer(hb, res.colorSpace)
                            val sw = hw?.copy(Bitmap.Config.ARGB_8888, false); hw?.recycle(); hb.close()
                            if (sw != null) {
                                val sc = if (sw.width > 576) Bitmap.createScaledBitmap(sw, 576, (sw.height * 576 / sw.width).coerceAtLeast(1), true).also { sw.recycle() } else sw
                                val bos = ByteArrayOutputStream(); sc.compress(Bitmap.CompressFormat.JPEG, 58, bos); sc.recycle()
                                b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                            }
                        } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(b64)
                    }
                    override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resume(null) }
                })
            } catch (_: Exception) { if (cont.isActive) cont.resume(null) }
        }
    }

    fun clickNode(id: Int): Boolean {
        var t: AccessibilityNodeInfo? = nodeCache[id] ?: return false
        while (t != null && !t.isClickable) t = t.parent
        return t?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
    }

    fun typeInNode(id: Int?, text: String, pressEnter: Boolean): Boolean {
        val t = if (id != null) nodeCache[id] else rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (t == null) return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        val ok = t.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (ok && pressEnter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) t.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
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