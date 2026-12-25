package com.ultron.agent

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import kotlin.math.abs

enum class OrbState { STANDBY, LISTENING, THINKING, SPEAKING }

class FloatingOrb(
    private val context: Context,
    private val onTap: () -> Unit,
    private val onLongPress: () -> Unit
) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private var orbView: OrbView? = null
    private var params: WindowManager.LayoutParams? = null
    private var currentState: OrbState = OrbState.STANDBY

    fun show() {
        if (orbView != null) return
        if (!Settings.canDrawOverlays(context)) return

        val sizePx = (56 * context.resources.displayMetrics.density).toInt()
        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = context.resources.displayMetrics.widthPixels - sizePx - 16
            y = context.resources.displayMetrics.heightPixels / 3
        }

        val view = OrbView(context).apply {
            setState(currentState)
            var startX = 0
            var startY = 0
            var touchX = 0f
            var touchY = 0f
            var downTime = 0L
            var dragged = false

            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = lp.x
                        startY = lp.y
                        touchX = event.rawX
                        touchY = event.rawY
                        downTime = System.currentTimeMillis()
                        dragged = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - touchX).toInt()
                        val dy = (event.rawY - touchY).toInt()
                        if (abs(dx) > 12 || abs(dy) > 12) dragged = true
                        lp.x = startX + dx
                        lp.y = startY + dy
                        try {
                            wm?.updateViewLayout(this, lp)
                        } catch (_: Exception) {}
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val held = System.currentTimeMillis() - downTime
                        if (!dragged) {
                            if (held >= 550) onLongPress() else onTap()
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        try {
            wm?.addView(view, lp)
            orbView = view
            params = lp
        } catch (_: Exception) {
            orbView = null
        }
    }

    fun setState(state: OrbState) {
        currentState = state
        orbView?.setState(state)
    }

    fun hide() {
        orbView?.let { v ->
            v.stopAnim()
            try {
                wm?.removeView(v)
            } catch (_: Exception) {}
        }
        orbView = null
        params = null
    }

    private class OrbView(context: Context) : View(context) {
        private var pulse = 0.85f
        private var state = OrbState.STANDBY
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private val animator = ValueAnimator.ofFloat(0.75f, 1.0f).apply {
            duration = 1000
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = LinearInterpolator()
            addUpdateListener {
                pulse = it.animatedValue as Float
                invalidate()
            }
            start()
        }

        fun setState(s: OrbState) {
            state = s
            animator.duration = when (s) {
                OrbState.STANDBY -> 1400
                OrbState.LISTENING -> 520
                OrbState.THINKING -> 380
                OrbState.SPEAKING -> 620
            }
            invalidate()
        }

        fun stopAnim() {
            animator.cancel()
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val maxR = (width.coerceAtMost(height) / 2f) - 2f

            val coreColor = when (state) {
                OrbState.STANDBY -> Color.parseColor("#FF3B30")
                OrbState.LISTENING -> Color.parseColor("#00E5FF")
                OrbState.THINKING -> Color.parseColor("#FF9500")
                OrbState.SPEAKING -> Color.parseColor("#4ADE80")
            }

            fillPaint.shader = RadialGradient(
                cx, cy, maxR * pulse,
                intArrayOf(
                    Color.argb(200, Color.red(coreColor), Color.green(coreColor), Color.blue(coreColor)),
                    Color.argb(60, Color.red(coreColor), Color.green(coreColor), Color.blue(coreColor)),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, maxR * pulse, fillPaint)

            ringPaint.color = coreColor
            canvas.drawCircle(cx, cy, maxR * 0.52f, ringPaint)

            innerPaint.color = Color.argb(235, 10, 14, 20)
            canvas.drawCircle(cx, cy, maxR * 0.44f, innerPaint)

            innerPaint.color = coreColor
            canvas.drawCircle(cx, cy, maxR * 0.22f * pulse, innerPaint)
        }
    }
}