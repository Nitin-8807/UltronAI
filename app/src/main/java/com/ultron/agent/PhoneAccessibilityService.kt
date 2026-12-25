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
    private var labelCache: Map<Int, String> = emptyMap()

    override fun onServiceConnected() { super.onServiceConnected(); instance = this }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit
    override fun onDestroy() { instance = null; nodeCache = emptyMap(); centerCache = emptyMap(); labelCache = emptyMap(); super.onDestroy() }

    fun screenSize(): Pair<Int, Int> = resources.displayMetrics.let { it.widthPixels to it.heightPixels }
    fun nodeCenter(id: Int): Pair<Int, Int>? = centerCache[id]
    fun findNodeByLabel(query: String): Pair<Int, Pair<Int, Int>>? {
        dumpScreen(); val q = query.trim().lowercase(); if (q.length < 2) return null
        val ch = labelCache.entries.firstOrNull { it.value.equals(q, true) } ?: labelCache.entries.firstOrNull { it.value.lowercase().contains(q) } ?: return null
        return ch.key to (centerCache[ch.key] ?: return null)
    }
    fun hasPasswordField(): Boolean {
        fun chk(n: AccessibilityNodeInfo?): Boolean { if (n == null) return false; if (n.isPassword) return true; for (i in 0 until n.childCount) if (chk(n.getChild(i))) return true; return false }
        return chk(rootInActiveWindow)
    }
    fun dumpScreen(): String {
        val root = rootInActiveWindow ?: return "NO_ACTIVE_WINDOW"
        val map = mutableMapOf<Int, AccessibilityNodeInfo>(); val centers = mutableMapOf<Int, Pair<Int, Int>>(); val labels = mutableMapOf<Int, String>()
        val lines = mutableListOf<String>(); var nextId = 1
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || nextId > 75 || !n.isVisibleToUser) return
            val t = if (n.isPassword) "••••" else n.text?.toString()?.trim().orEmpty().take(48)
            val d = if (n.isPassword) "password" else n.contentDescription?.toString()?.trim().orEmpty().take(48)
            if (t.isNotEmpty() || d.isNotEmpty() || n.isClickable || n.isEditable || n.isScrollable) {
                val r = Rect(); n.getBoundsInScreen(r)
                if (!r.isEmpty && r.width() > 8 && r.height() > 8) {
                    val id = nextId++; map[id] = n; centers[id] = r.centerX() to r.centerY()
                    val f = buildString { if (n.isClickable) append("C"); if (n.isEditable) append("E"); if (n.isScrollable) append("S") }
                    val c = n.className?.toString()?.substringAfterLast('.') ?: "View"; val l = listOf(t, d).filter { it.isNotBlank() }.joinToString("|")
                    if (l.isNotBlank() && !n.isPassword) labels[id] = l
                    lines.add("[$id]($c${if (f.isNotEmpty()) ":$f" else ""})\"$l\"@(${r.centerX()},${r.centerY()})")
                }
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root); nodeCache = map; centerCache = centers; labelCache = labels; val (w, h) = screenSize()
        return buildString { appendLine("${w}x${h} PKG:${root.packageName ?: "?"}"); if (lines.isEmpty()) appendLine("(No readable UI nodes)") else lines.forEach { appendLine(it) } }
    }
    suspend fun captureScreenshotBase64(): String? = withTimeoutOrNull(2600L) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || hasPasswordField()) return@withTimeoutOrNull null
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
                                val bos = ByteArrayOutputStream(); sc.compress(Bitmap.CompressFormat.JPEG, 58, bos); sc.recycle(); b64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
                            }
                        } catch (_: Exception) {}
                        if (cont.isActive) cont.resume(b64)
                    }
                    override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resume(null) }
                })
            } catch (_: Exception) { if (cont.isActive) cont.resume(null) }
        }
    }
    fun clickNode(id: Int): Boolean { var t: AccessibilityNodeInfo? = nodeCache[id] ?: return false; while (t != null && !t.isClickable) t = t.parent; return t?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true }
    fun typeInNode(id: Int?, text: String, pressEnter: Boolean): Boolean {
        val t = if (id != null) nodeCache[id] else rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        val ok = t?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }) == true
        if (ok && pressEnter && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) t?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        return ok
    }
    suspend fun tap(x: Float, y: Float): Boolean = suspendCancellableCoroutine { cont ->
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 0, 80)).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() { override fun onCompleted(gd: GestureDescription?) { if (cont.isActive) cont.resume(true) }; override fun onCancelled(gd: GestureDescription?) { if (cont.isActive) cont.resume(false) } }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }
    suspend fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long = 340): Boolean = suspendCancellableCoroutine { cont ->
        val g = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 0, ms)).build()
        val ok = dispatchGesture(g, object : GestureResultCallback() { override fun onCompleted(gd: GestureDescription?) { if (cont.isActive) cont.resume(true) }; override fun onCancelled(gd: GestureDescription?) { if (cont.isActive) cont.resume(false) } }, null)
        if (!ok && cont.isActive) cont.resume(false)
    }
    fun goBack() = performGlobalAction(GLOBAL_ACTION_BACK)
    fun goHome() = performGlobalAction(GLOBAL_ACTION_HOME)
    fun openRecents() = performGlobalAction(GLOBAL_ACTION_RECENTS)
    fun openNotifications() = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun openQuickSettings() = performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
}