package com.ultron.agent
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.*
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

enum class OrbState { STANDBY, LISTENING, THINKING, SPEAKING }

object CursorController {
    private val h = Handler(Looper.getMainLooper()); private var wm: WindowManager? = null; private var view: HoloCursorView? = null
    private var appCtx: Context? = null; private var curX = 540f; private var curY = 1200f; private val hideRun = Runnable { removeNow() }
    fun init(ctx: Context) { appCtx = ctx.applicationContext; wm = appCtx?.getSystemService(WindowManager::class.java) }
    fun moveAndPulse(x: Int, y: Int, label: String? = null) {
        h.post {
            val ctx = appCtx ?: return@post; if (!Settings.canDrawOverlays(ctx)) return@post
            if (view == null) {
                val p = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
                val v = HoloCursorView(ctx); try { wm?.addView(v, p); view = v } catch (_: Exception) { return@post }
            }
            val v = view ?: return@post; val sx = curX; val sy = curY; val tx = x.toFloat(); val ty = y.toFloat(); curX = tx; curY = ty; v.setActionLabel(label)
            ValueAnimator.ofFloat(0f, 1f).apply { duration = 280L; interpolator = DecelerateInterpolator(); addUpdateListener { a -> val f = a.animatedValue as Float; v.updatePos(sx + (tx - sx) * f, sy + (ty - sy) * f) }; start() }
            v.triggerShockwave(); h.removeCallbacks(hideRun); h.postDelayed(hideRun, 1700L)
        }
    }
    fun hide() { h.post { removeNow() } }
    private fun removeNow() { view?.let { try { wm?.removeView(it) } catch (_: Exception) {} }; view = null }
    private class HoloCursorView(ctx: Context) : View(ctx) {
        private var px = 540f; private var py = 1200f; private val trail = ArrayList<PointF>(); private var ripple = 0f; private var label: String? = null
        private val d = ctx.resources.displayMetrics.density
        private val glow = Paint(Paint.ANTI_ALIAS_FLAG); private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#00E5FF"); style = Paint.Style.STROKE; strokeWidth = 2f * d }
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.6f * d }
        private val pill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(215, 8, 13, 24); style = Paint.Style.FILL }
        private val txtP = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#00E5FF"); textSize = 10.5f * d; typeface = Typeface.MONOSPACE; isFakeBoldText = true }
        private val path = Path()
        fun setActionLabel(l: String?) { label = l?.take(14)?.uppercase(); invalidate() }
        fun updatePos(nx: Float, ny: Float) { trail.add(0, PointF(px, py)); while (trail.size > 6) trail.removeAt(trail.lastIndex); px = nx; py = ny; invalidate() }
        fun triggerShockwave() { ValueAnimator.ofFloat(0f, 1f).apply { duration = 480L; interpolator = DecelerateInterpolator(); addUpdateListener { ripple = it.animatedValue as Float; invalidate() }; start() } }
        override fun onDraw(c: Canvas) {
            for (i in trail.indices) { val pt = trail[i]; glow.shader = null; glow.color = Color.argb(((1f - i/6f)*140).toInt(), 0, 229, 255); c.drawCircle(pt.x, pt.y, ((7f - i*0.9f)*d*0.7f).coerceAtLeast(2f), glow) }
            glow.shader = RadialGradient(px, py, 26f*d, intArrayOf(Color.argb(120, 0, 229, 255), Color.TRANSPARENT), null, Shader.TileMode.CLAMP); c.drawCircle(px, py, 26f*d, glow)
            if (ripple > 0.01f && ripple < 0.99f) { ring.color = Color.argb(((1f-ripple)*240).toInt(), 0, 229, 255); c.drawCircle(px, py, ripple*38f*d, ring); val r2 = (ripple-0.18f).coerceAtLeast(0f); if (r2>0f) { ring.color = Color.argb(((1f-r2)*190).toInt(), 255, 45, 85); c.drawCircle(px, py, r2*28f*d, ring) } }
            ring.color = Color.argb(190, 0, 229, 255); ring.strokeWidth = 1.6f*d; c.drawCircle(px, py, 10f*d, ring)
            val s = d*0.95f; path.reset(); path.moveTo(px, py); path.lineTo(px, py+24f*s); path.lineTo(px+6.5f*s, py+18f*s); path.lineTo(px+13f*s, py+25f*s); path.lineTo(px+16.5f*s, py+21.5f*s); path.lineTo(px+10f*s, py+14.5f*s); path.lineTo(px+18f*s, py+13.5f*s); path.close()
            c.drawPath(path, arrow); c.drawPath(path, rim)
            label?.takeIf { it.isNotBlank() }?.let { txt -> val tw = txtP.measureText(txt); val bx = px+18f*d; val by = py-8f*d; val r = RectF(bx, by-14f*d, bx+tw+14f*d, by+6f*d); c.drawRoundRect(r, 10f*d, 10f*d, pill); ring.color = Color.argb(170, 0, 229, 255); ring.strokeWidth = 1f*d; c.drawRoundRect(r, 10f*d, 10f*d, ring); c.drawText(txt, bx+7f*d, by-0.5f*d, txtP) }
        }
    }
}

class FloatingOrb(private val context: Context, private val onSingleTap: () -> Unit, private val onSendChat: (String) -> Unit, private val onAskVision: () -> Unit, private val onOpenCamera: () -> Unit, private val onStopTask: () -> Unit) {
    private val wm = context.getSystemService(WindowManager::class.java); private val handler = Handler(Looper.getMainLooper())
    private var orbView: OrbView? = null; private var chatPanel: LinearLayout? = null; private var currentState = OrbState.STANDBY; private var lastTapMs = 0L
    private val tapRun = Runnable { onSingleTap() }; private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()
    fun show() {
        CursorController.init(context); if (orbView != null || !Settings.canDrawOverlays(context)) return
        val sz = dp(58); val lp = WindowManager.LayoutParams(sz, sz, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = context.resources.displayMetrics.widthPixels - sz - dp(10); y = context.resources.displayMetrics.heightPixels / 3 }
        val v = OrbView(context).apply {
            setState(currentState); var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var dm = 0L; var drag = false
            setOnTouchListener { _, ev -> when (ev.action) {
                MotionEvent.ACTION_DOWN -> { sx = lp.x; sy = lp.y; tx = ev.rawX; ty = ev.rawY; dm = System.currentTimeMillis(); drag = false; true }
                MotionEvent.ACTION_MOVE -> { val dx = (ev.rawX-tx).toInt(); val dy = (ev.rawY-ty).toInt(); if (abs(dx)>12||abs(dy)>12) drag = true; lp.x = sx+dx; lp.y = sy+dy; try { wm?.updateViewLayout(this, lp) } catch (_: Exception) {}; true }
                MotionEvent.ACTION_UP -> { if (!drag) { val now = System.currentTimeMillis(); if (now-dm>=520L || now-lastTapMs<290L) { handler.removeCallbacks(tapRun); lastTapMs = 0L; toggleChatPanel() } else { lastTapMs = now; handler.postDelayed(tapRun, 290L) } }; true }
                else -> false
            } }
        }
        try { wm?.addView(v, lp); orbView = v } catch (_: Exception) { orbView = null }
    }
    fun toggleChatPanel() { if (chatPanel != null) hideChatPanel() else showChatPanel() }
    fun showChatPanel() {
        if (chatPanel != null || !Settings.canDrawOverlays(context)) return
        val panel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(12), dp(14), dp(14)); background = GradientDrawable().apply { setColor(Color.parseColor("#E00A0F1C")); cornerRadius = dp(22).toFloat(); setStroke(dp(1), Color.parseColor("#6600E5FF")) } }
        val hdr = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        hdr.addView(TextView(context).apply { text = "ULTRON LIVE"; setTextColor(Color.parseColor("#00E5FF")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f); typeface = Typeface.MONOSPACE; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) })
        hdr.addView(TextView(context).apply { text = " EYE "; setTextColor(Color.parseColor("#38BDF8")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); setOnClickListener { hideChatPanel(); onAskVision() } })
        hdr.addView(TextView(context).apply { text = " CAM "; setTextColor(Color.parseColor("#C084FC")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); setOnClickListener { hideChatPanel(); onOpenCamera() } })
        hdr.addView(TextView(context).apply { text = " STOP "; setTextColor(Color.parseColor("#FF9500")); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); setOnClickListener { onStopTask(); hideChatPanel() } })
        hdr.addView(TextView(context).apply { text = "  ✕"; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); setOnClickListener { hideChatPanel() } })
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, 0) }
        val inp = EditText(context).apply { hint = "Ask Skydive Ultron..."; setHintTextColor(Color.parseColor("#8B949E")); setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f); setSingleLine(true); imeOptions = EditorInfo.IME_ACTION_SEND; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) }
        val go = Button(context).apply { text = "GO"; setTextColor(Color.WHITE); background = GradientDrawable().apply { setColor(Color.parseColor("#FF2D55")); cornerRadius = dp(14).toFloat() }; setOnClickListener { inp.text.toString().trim().takeIf { it.isNotEmpty() }?.let { hideChatPanel(); onSendChat(it) } } }
        inp.setOnEditorActionListener { _, _, _ -> inp.text.toString().trim().takeIf { it.isNotEmpty() }?.let { hideChatPanel(); onSendChat(it) }; true }
        row.addView(inp); row.addView(go); panel.addView(hdr); panel.addView(row)
        val lp = WindowManager.LayoutParams((context.resources.displayMetrics.widthPixels * 0.90f).toInt(), WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; y = dp(86); softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE }
        try { wm?.addView(panel, lp); chatPanel = panel; inp.requestFocus(); handler.postDelayed({ try { context.getSystemService(InputMethodManager::class.java)?.showSoftInput(inp, InputMethodManager.SHOW_IMPLICIT) } catch (_: Exception) {} }, 120) } catch (_: Exception) { chatPanel = null }
    }
    fun hideChatPanel() { chatPanel?.let { p -> try { context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(p.windowToken, 0) } catch (_: Exception) {}; try { wm?.removeView(p) } catch (_: Exception) {} }; chatPanel = null }
    fun setState(s: OrbState) { currentState = s; orbView?.setState(s) }
    fun hide() { handler.removeCallbacks(tapRun); hideChatPanel(); CursorController.hide(); orbView?.let { it.stopAnim(); try { wm?.removeView(it) } catch (_: Exception) {} }; orbView = null }
    private class OrbView(context: Context) : View(context) {
        private var pulse = 0.85f; private var angle = 0f; private var state = OrbState.STANDBY
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG); private val glass = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 2.5f }
        private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4.5f; strokeCap = Paint.Cap.ROUND }
        private val anim = ValueAnimator.ofFloat(0f, 1f).apply { duration = 2600; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator(); addUpdateListener { val f = it.animatedValue as Float; angle = f*360f; pulse = 0.84f + 0.14f*kotlin.math.sin(f*Math.PI*2).toFloat(); invalidate() }; start() }
        fun setState(s: OrbState) { state = s; anim.duration = when (s) { OrbState.STANDBY -> 3200; OrbState.LISTENING -> 1400; OrbState.THINKING -> 900; OrbState.SPEAKING -> 1700 }; invalidate() }
        fun stopAnim() { anim.cancel() }
        override fun onDraw(c: Canvas) {
            val cx = width/2f; val cy = height/2f; val r = (width.coerceAtMost(height)/2f)-2f
            val c1 = when (state) { OrbState.STANDBY -> Color.parseColor("#FF2D55"); OrbState.LISTENING -> Color.parseColor("#00E5FF"); OrbState.THINKING -> Color.parseColor("#A855F7"); OrbState.SPEAKING -> Color.parseColor("#34D399") }
            val c2 = when (state) { OrbState.STANDBY -> Color.parseColor("#7C3AED"); OrbState.LISTENING -> Color.parseColor("#3B82F6"); OrbState.THINKING -> Color.parseColor("#FF9500"); OrbState.SPEAKING -> Color.parseColor("#00E5FF") }
            fill.shader = RadialGradient(cx, cy, r*pulse, intArrayOf(Color.argb(215, Color.red(c1), Color.green(c1), Color.blue(c1)), Color.argb(90, Color.red(c2), Color.green(c2), Color.blue(c2)), Color.TRANSPARENT), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP); c.drawCircle(cx, cy, r*pulse, fill)
            val ar = RectF(cx-r*0.62f, cy-r*0.62f, cx+r*0.62f, cy+r*0.62f); arc.color = c1; c.drawArc(ar, angle, 110f, false, arc); arc.color = c2; c.drawArc(ar, angle+180f, 95f, false, arc); c.drawCircle(cx, cy, r*0.44f, glass)
        }
    }
}