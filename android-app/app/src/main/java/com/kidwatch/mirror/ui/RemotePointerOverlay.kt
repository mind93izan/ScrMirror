package com.kidwatch.mirror.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlin.math.roundToInt

/**
 * Displays a brief, non-interactive pulsing red ring on the target screen so a remote helper
 * (e.g. helping parents/family in Adult Mode) can point out where to tap.
 * Zero battery usage when not pointing; auto-removes after 2.5 seconds.
 */
class RemotePointerOverlay(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var activeView: View? = null

    private val removeRunnable = Runnable {
        dismiss()
    }

    fun showAtNormalized(xNorm: Float, yNorm: Float, screenWidth: Int, screenHeight: Int) {
        mainHandler.post {
            if (!Settings.canDrawOverlays(context)) {
                return@post
            }
            dismiss()

            val density = context.resources.displayMetrics.density
            val sizePx = (72 * density).roundToInt()
            val xPx = (xNorm.coerceIn(0f, 1f) * screenWidth).roundToInt() - (sizePx / 2)
            val yPx = (yNorm.coerceIn(0f, 1f) * screenHeight).roundToInt() - (sizePx / 2)

            val ringView = PointerRingView(context, density)
            val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                layoutType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = xPx
                y = yPx
            }

            try {
                windowManager.addView(ringView, params)
                activeView = ringView
                mainHandler.postDelayed(removeRunnable, 2500L)
            } catch (_: Throwable) {
                activeView = null
            }
        }
    }

    fun dismiss() {
        mainHandler.removeCallbacks(removeRunnable)
        activeView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
            }
        }
        activeView = null
    }

    private class PointerRingView(context: Context, density: Float) : View(context) {
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(65, 239, 68, 68)
            style = Paint.Style.FILL
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(239, 68, 68)
            style = Paint.Style.STROKE
            strokeWidth = 4f * density
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val radius = (minOf(width, height) / 2f) - strokePaint.strokeWidth
            canvas.drawCircle(cx, cy, radius, fillPaint)
            canvas.drawCircle(cx, cy, radius, strokePaint)
            canvas.drawCircle(cx, cy, radius * 0.22f, dotPaint)
        }
    }
}
