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
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

enum class OrbState { STANDBY, LISTENING, THINKING, SPEAKING }

class FloatingOrb(
    private val context: Context,
    private val onSingleTap: () -> Unit,
    private val onSendChat: (String) -> Unit,
    private val onAskVision: () -> Unit,
    private val onStopTask: () -> Unit
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var orbView: OrbView? = null
    private var orbParams: WindowManager.LayoutParams? = null
    private var chatPanel: LinearLayout? = null
    private var currentState: OrbState = OrbState.STANDBY
    private var lastTapMs = 0L
    private val singleTapRunnable = Runnable { onSingleTap() }

    private fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    fun show() {
        if (orbView != null || !Settings.canDrawOverlays(context)) return
        val sizePx = dp(56)
        val lp = WindowManager.LayoutParams(
            sizePx, sizePx, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = context.resources.displayMetrics.widthPixels - sizePx - dp(10)
            y = context.resources.displayMetrics.heightPixels / 3
        }

        val view = OrbView(context).apply {
            setState(currentState)
            var sx = 0; var sy = 0; var tx = 0f; var ty = 0f; var downMs = 0L; var dragged = false
            setOnTouchListener { _, ev ->
                when (ev.action) {
                    MotionEvent.ACTION_DOWN -> {
                        sx = lp.x; sy = lp.y; tx = ev.rawX; ty = ev.rawY; downMs = System.currentTimeMillis(); dragged = false; true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (ev.rawX - tx).toInt(); val dy = (ev.rawY - ty).toInt()
                        if (abs(dx) > 12 || abs(dy) > 12) dragged = true
                        lp.x = sx + dx; lp.y = sy + dy
                        try { wm?.updateViewLayout(this, lp) } catch (_: Exception) {}
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragged) {
                            val held = System.currentTimeMillis() - downMs
                            val now = System.currentTimeMillis()
                            if (held >= 520L) {
                                handler.removeCallbacks(singleTapRunnable)
                                toggleChatPanel()
                            } else if (now - lastTapMs < 290L) {
                                handler.removeCallbacks(singleTapRunnable)
                                lastTapMs = 0L
                                toggleChatPanel()
                            } else {
                                lastTapMs = now
                                handler.postDelayed(singleTapRunnable, 290L)
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
        }
        try { wm?.addView(view, lp); orbView = view; orbParams = lp } catch (_: Exception) { orbView = null }
    }

    fun toggleChatPanel() {
        if (chatPanel != null) hideChatPanel() else showChatPanel()
    }

    fun showChatPanel() {
        if (chatPanel != null || !Settings.canDrawOverlays(context)) return
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC0B0F16"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(2), Color.parseColor("#FF3B30"))
            }
        }

        val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(context).apply {
            text = "ULTRON LIVE"; setTextColor(Color.parseColor("#FF3B30"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val eyeBtn = TextView(context).apply {
            text = "  EYE  "; setTextColor(Color.parseColor("#00E5FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setOnClickListener { hideChatPanel(); onAskVision() }
        }
        val stopBtn = TextView(context).apply {
            text = "  STOP  "; setTextColor(Color.parseColor("#FF9500"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setOnClickListener { onStopTask(); hideChatPanel() }
        }
        val closeBtn = TextView(context).apply {
            text = "  X "; setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setOnClickListener { hideChatPanel() }
        }
        header.addView(title); header.addView(eyeBtn); header.addView(stopBtn); header.addView(closeBtn)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val input = EditText(context).apply {
            hint = "Command Ultron..."
            setHintTextColor(Color.parseColor("#6E7681"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEND
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val goBtn = Button(context).apply {
            text = "GO"; setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#FF3B30"))
            setOnClickListener {
                val txt = input.text.toString().trim()
                if (txt.isNotEmpty()) { hideChatPanel(); onSendChat(txt) }
            }
        }
        input.setOnEditorActionListener { _, _, _ ->
            val txt = input.text.toString().trim()
            if (txt.isNotEmpty()) { hideChatPanel(); onSendChat(txt) }
            true
        }
        row.addView(input); row.addView(goBtn)
        panel.addView(header); panel.addView(row)

        val widthPx = (context.resources.displayMetrics.widthPixels * 0.88f).toInt()
        val lp = WindowManager.LayoutParams(
            widthPx, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(90)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        }
        try {
            wm?.addView(panel, lp); chatPanel = panel
            input.requestFocus()
            handler.postDelayed({
                try { context.getSystemService(InputMethodManager::class.java)?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) } catch (_: Exception) {}
            }, 120)
        } catch (_: Exception) { chatPanel = null }
    }

    fun hideChatPanel() {
        chatPanel?.let { p ->
            try { context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(p.windowToken, 0) } catch (_: Exception) {}
            try { wm?.removeView(p) } catch (_: Exception) {}
        }
        chatPanel = null
    }

    fun setState(s: OrbState) { currentState = s; orbView?.setState(s) }
    fun hide() {
        handler.removeCallbacks(singleTapRunnable)
        hideChatPanel()
        orbView?.let { v -> v.stopAnim(); try { wm?.removeView(v) } catch (_: Exception) {} }
        orbView = null; orbParams = null
    }

    private class OrbView(context: Context) : View(context) {
        private var pulse = 0.85f; private var state = OrbState.STANDBY
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f }
        private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val animator = ValueAnimator.ofFloat(0.76f, 1.0f).apply {
            duration = 1200; repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE
            interpolator = LinearInterpolator(); addUpdateListener { pulse = it.animatedValue as Float; invalidate() }; start()
        }
        fun setState(s: OrbState) {
            state = s
            animator.duration = when (s) { OrbState.STANDBY -> 1400; OrbState.LISTENING -> 500; OrbState.THINKING -> 360; OrbState.SPEAKING -> 600 }
            invalidate()
        }
        fun stopAnim() { animator.cancel() }
        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f; val cy = height / 2f; val r = (width.coerceAtMost(height) / 2f) - 2f
            val c = when (state) { OrbState.STANDBY -> Color.parseColor("#FF3B30"); OrbState.LISTENING -> Color.parseColor("#00E5FF"); OrbState.THINKING -> Color.parseColor("#FF9500"); OrbState.SPEAKING -> Color.parseColor("#4ADE80") }
            fillPaint.shader = RadialGradient(cx, cy, r * pulse, intArrayOf(Color.argb(200, Color.red(c), Color.green(c), Color.blue(c)), Color.argb(55, Color.red(c), Color.green(c), Color.blue(c)), Color.TRANSPARENT), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, r * pulse, fillPaint)
            ringPaint.color = c; canvas.drawCircle(cx, cy, r * 0.52f, ringPaint)
            innerPaint.color = Color.argb(235, 10, 14, 20); canvas.drawCircle(cx, cy, r * 0.44f, innerPaint)
            innerPaint.color = c; canvas.drawCircle(cx, cy, r * 0.22f * pulse, innerPaint)
        }
    }
}