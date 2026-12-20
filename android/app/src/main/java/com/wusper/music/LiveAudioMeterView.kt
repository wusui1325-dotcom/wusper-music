package com.wusper.music

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.max

/**
 * Razor-thin architectural monochrome real-time RMS + Peak dBFS meter
 * driven directly by AudioVisualizerBus live PCM telemetry.
 */
class LiveAudioMeterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var isPlayingProvider: () -> Boolean = { false }

    private var active = false
    private var consumerRegistered = false
    private var smoothRms = 0f
    private var peakHold = 0f
    private var peakHoldTimer = 0f
    private var lastFrameMs = SystemClock.uptimeMillis()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val peakPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setMeterActive(on: Boolean) {
        if (active == on) return
        active = on
        removeCallbacks(tickRunnable)
        if (on) {
            if (!consumerRegistered) {
                AudioVisualizerBus.registerConsumer()
                consumerRegistered = true
            }
            lastFrameMs = SystemClock.uptimeMillis()
            postOnAnimation(tickRunnable)
        } else {
            if (consumerRegistered) {
                AudioVisualizerBus.unregisterConsumer()
                consumerRegistered = false
            }
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tickRunnable)
        if (consumerRegistered) {
            AudioVisualizerBus.unregisterConsumer()
            consumerRegistered = false
        }
        active = false
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 1f) return

        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameMs).coerceIn(4L, 64L)) / 1000f
        lastFrameMs = now

        val playing = isPlayingProvider() &&
            (System.currentTimeMillis() - AudioVisualizerBus.lastSampleTimeMs) < 2500L

        val targetNorm = if (playing) {
            ((AudioVisualizerBus.liveRmsDb + 60f) / 56f).coerceIn(0f, 1f)
        } else 0f

        val peakNorm = if (playing) {
            ((AudioVisualizerBus.livePeakDb + 60f) / 56f).coerceIn(0f, 1f)
        } else 0f

        smoothRms = if (targetNorm > smoothRms) {
            smoothRms * 0.45f + targetNorm * 0.55f
        } else {
            smoothRms * 0.84f + targetNorm * 0.16f
        }
        if (smoothRms < 0.004f) smoothRms = 0f

        val curPeak = max(smoothRms, peakNorm)
        if (curPeak >= peakHold) {
            peakHold = curPeak
            peakHoldTimer = 0.45f
        } else {
            peakHoldTimer -= dt
            if (peakHoldTimer <= 0f) {
                peakHold = max(smoothRms, peakHold - dt * 0.55f)
            }
        }

        val fgColor = ContextCompat.getColor(context, R.color.fg)
        val radius = h * 0.5f

        // Background rail
        trackPaint.color = Color.argb(32, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)

        // Active RMS bar (center-out mirrored architectural meter)
        val halfW = w * 0.5f
        if (smoothRms > 0.005f) {
            val span = halfW * smoothRms
            fillPaint.color = Color.argb(215, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
            rect.set(halfW - span, 0f, halfW + span, h)
            canvas.drawRoundRect(rect, radius, radius, fillPaint)
        }

        // Peak hold ticks on both left & right
        if (peakHold > 0.02f) {
            val tickW = max(2f, h * 0.7f)
            val pSpan = (halfW - tickW) * peakHold
            peakPaint.color = fgColor
            rect.set(halfW - pSpan - tickW, 0f, halfW - pSpan, h)
            canvas.drawRoundRect(rect, radius, radius, peakPaint)
            rect.set(halfW + pSpan, 0f, halfW + pSpan + tickW, h)
            canvas.drawRoundRect(rect, radius, radius, peakPaint)
        }
    }
}
