package com.wusper.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

class AudioRippleVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var isPlayingProvider: () -> Boolean = { false }
    var bitrateTextProvider: () -> String = { "" }

    private var active = false
    private var trailBitmap: Bitmap? = null
    private var trailCanvas: Canvas? = null

    private var fftBufReal = FloatArray(4096)
    private var fftBufImag = FloatArray(4096)
    private var sampleBuf = FloatArray(4096)
    private var hannWindow = FloatArray(4096)
    private var lastFftSize = 0

    private var smoothBins = FloatArray(256)
    private var peakCaps = FloatArray(256)
    private var peakHoldTimer = FloatArray(256)

    private var rotationAngle = 0f
    private var beatEnergy = 0f
    private var prevBass = 0f
    private var bassAvg = 0.12f
    private var lastFrameMs = SystemClock.uptimeMillis()
    private var fpsSmooth = 60f
    private var lastGlowVal = -1f

    private data class RippleRing(var radius: Float, var alpha: Float, var speed: Float, var stroke: Float)
    private val ripples = ArrayList<RippleRing>(16)

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        textSize = 24f
    }
    private val fadePaint = Paint()
    private val wavePath = Path()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!active) return
            invalidate()
            postOnAnimation(this)
        }
    }

    fun setVisualizerActive(on: Boolean) {
        if (active == on) return
        active = on
        removeCallbacks(tickRunnable)
        if (on) {
            lastFrameMs = SystemClock.uptimeMillis()
            postOnAnimation(tickRunnable)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active) {
            removeCallbacks(tickRunnable)
            postOnAnimation(tickRunnable)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tickRunnable)
        trailBitmap?.recycle()
        trailBitmap = null
        trailCanvas = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        trailBitmap?.recycle()
        if (w > 0 && h > 0) {
            trailBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            trailCanvas = Canvas(trailBitmap!!)
        } else {
            trailBitmap = null
            trailCanvas = null
        }
    }

    private fun ensureFftBuffers(size: Int) {
        val valid = when (size) {
            256, 512, 1024, 2048, 4096 -> size
            else -> 4096
        }
        if (lastFftSize == valid) return
        lastFftSize = valid
        fftBufReal = FloatArray(valid)
        fftBufImag = FloatArray(valid)
        sampleBuf = FloatArray(valid)
        hannWindow = FloatArray(valid) { i ->
            (0.5 * (1.0 - cos(2.0 * PI * i / (valid - 1)))).toFloat()
        }
    }

    private fun computeRadix2Fft(real: FloatArray, imag: FloatArray, n: Int) {
        // Bit-reversal permutation
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = real[i]; real[i] = real[j]; real[j] = tr
                val ti = imag[i]; imag[i] = imag[j]; imag[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val ang = -2.0 * PI / len
            val wLenR = cos(ang).toFloat()
            val wLenI = sin(ang).toFloat()
            var i = 0
            while (i < n) {
                var wR = 1f
                var wI = 0f
                for (k in 0 until half) {
                    val uR = real[i + k]
                    val uI = imag[i + k]
                    val vR = real[i + k + half] * wR - imag[i + k + half] * wI
                    val vI = real[i + k + half] * wI + imag[i + k + half] * wR
                    real[i + k] = uR + vR
                    imag[i + k] = uI + vI
                    real[i + k + half] = uR - vR
                    imag[i + k + half] = uI - vI
                    val nextWR = wR * wLenR - wI * wLenI
                    wI = wR * wLenI + wI * wLenR
                    wR = nextWR
                }
                i += len
            }
            len = len shl 1
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 4f || h <= 4f) return

        val now = SystemClock.uptimeMillis()
        val dt = ((now - lastFrameMs).coerceIn(4L, 64L)) / 1000f
        lastFrameMs = now
        val instFps = if (dt > 0f) 1f / dt else 60f
        fpsSmooth = fpsSmooth * 0.9f + instFps * 0.1f

        val p = AudioVisualizerBus.params
        val fgColor = ContextCompat.getColor(context, R.color.fg)
        val mutedColor = ContextCompat.getColor(context, R.color.fg_muted)
        val bgColor = ContextCompat.getColor(context, R.color.surface_2)
        val dp = resources.displayMetrics.density

        ensureFftBuffers(p.fftSize)
        val fftN = lastFftSize
        val densityCount = p.density.coerceIn(24, 256)
        if (smoothBins.size != densityCount) {
            smoothBins = FloatArray(densityCount)
            peakCaps = FloatArray(densityCount)
            peakHoldTimer = FloatArray(densityCount)
        }

        val playing = isPlayingProvider()
        val hasAudio = playing && AudioVisualizerBus.copyLatestSamples(sampleBuf, fftN)

        var bassEnergy = 0f
        var midEnergy = 0f
        var trebleEnergy = 0f

        if (hasAudio) {
            for (i in 0 until fftN) {
                fftBufReal[i] = sampleBuf[i] * hannWindow[i]
                fftBufImag[i] = 0f
            }
            computeRadix2Fft(fftBufReal, fftBufImag, fftN)

            val halfN = fftN / 2
            val invN = 2.0f / fftN
            val smooth = p.smoothing.coerceIn(0f, 0.97f)
            val gain = p.sensitivity.coerceIn(0.2f, 4.0f)

            var bSum = 0f; var bCnt = 0
            var mSum = 0f; var mCnt = 0
            var tSum = 0f; var tCnt = 0

            for (i in 0 until densityCount) {
                // Logarithmic frequency mapping from 20Hz..16kHz
                val frac0 = i.toFloat() / densityCount
                val frac1 = (i + 1f) / densityCount
                val binStart = max(1, (Math.pow(halfN.toDouble(), frac0.toDouble())).toInt())
                val binEnd = max(binStart + 1, min(halfN - 1, (Math.pow(halfN.toDouble(), frac1.toDouble())).toInt()))
                var magSum = 0f
                for (b in binStart..binEnd) {
                    val mag = hypot(fftBufReal[b].toDouble(), fftBufImag[b].toDouble()).toFloat() * invN
                    magSum += mag
                }
                val avgMag = magSum / (binEnd - binStart + 1)
                val dbScaled = (ln(1f + avgMag * 28f) / 3.2f).coerceIn(0f, 1.8f)

                val bandWeight = when {
                    frac0 < 0.22f -> p.bassWeight
                    frac0 < 0.62f -> p.midWeight
                    else -> p.trebleWeight
                }
                val target = (dbScaled * gain * bandWeight).coerceIn(0f, 1.5f)
                smoothBins[i] = smoothBins[i] * smooth + target * (1f - smooth)

                when {
                    frac0 < 0.22f -> { bSum += smoothBins[i]; bCnt++ }
                    frac0 < 0.62f -> { mSum += smoothBins[i]; mCnt++ }
                    else -> { tSum += smoothBins[i]; tCnt++ }
                }

                if (smoothBins[i] >= peakCaps[i]) {
                    peakCaps[i] = smoothBins[i]
                    peakHoldTimer[i] = 0.22f
                } else {
                    peakHoldTimer[i] -= dt
                    if (peakHoldTimer[i] <= 0f) {
                        peakCaps[i] = max(smoothBins[i], peakCaps[i] - dt * 0.55f)
                    }
                }
            }
            bassEnergy = if (bCnt > 0) bSum / bCnt else 0f
            midEnergy = if (mCnt > 0) mSum / mCnt else 0f
            trebleEnergy = if (tCnt > 0) tSum / tCnt else 0f
        } else {
            val tSec = now / 1000f
            val smooth = p.smoothing.coerceIn(0f, 0.97f)
            for (i in 0 until densityCount) {
                val idleTarget = if (playing) {
                    (0.14f + 0.10f * sin(tSec * 2.6f + i * 0.28f)).coerceAtLeast(0.03f)
                } else {
                    (0.04f + 0.025f * sin(tSec * 1.1f + i * 0.18f)).coerceAtLeast(0.01f)
                }
                smoothBins[i] = smoothBins[i] * smooth + idleTarget * (1f - smooth)
                peakCaps[i] = max(smoothBins[i], peakCaps[i] - dt * 0.45f)
            }
            bassEnergy = if (playing) 0.15f else 0.04f
            midEnergy = bassEnergy * 0.8f
            trebleEnergy = bassEnergy * 0.6f
        }

        // Beat detection for pulse scale & camera micro-shake & expanding ripples
        bassAvg = bassAvg * 0.94f + bassEnergy * 0.06f
        val bassDelta = bassEnergy - prevBass
        prevBass = bassEnergy
        if (hasAudio && bassEnergy > max(0.24f, bassAvg * 1.18f) && bassDelta > 0.025f) {
            beatEnergy = min(1f, beatEnergy + 0.62f)
            if (ripples.size < 12) {
                ripples.add(
                    RippleRing(
                        radius = min(w, h) * 0.18f * p.scale,
                        alpha = 0.72f,
                        speed = min(w, h) * (0.28f + bassEnergy * 0.22f),
                        stroke = max(1f, p.lineWidth * dp * 0.55f)
                    )
                )
            }
        }
        beatEnergy = max(0f, beatEnergy - dt * 3.2f)
        rotationAngle += p.rotationSpeed * dt * (1f + beatEnergy * 0.6f)

        // Draw onto trail offscreen buffer
        val tc = trailCanvas
        val tb = trailBitmap
        if (tc != null && tb != null) {
            val fadeAlpha = ((1f - p.trail.coerceIn(0f, 0.96f)) * 255f).toInt().coerceIn(10, 255)
            fadePaint.color = Color.argb(
                fadeAlpha,
                Color.red(bgColor),
                Color.green(bgColor),
                Color.blue(bgColor)
            )
            tc.drawRect(0f, 0f, w, h, fadePaint)

            val shakeAmp = beatEnergy * p.beatShake * 3.8f * dp
            val shakeX = if (shakeAmp > 0.1f) (Random.nextFloat() * 2f - 1f) * shakeAmp else 0f
            val shakeY = if (shakeAmp > 0.1f) (Random.nextFloat() * 2f - 1f) * shakeAmp else 0f

            val cx = w * 0.5f + shakeX
            val cy = h * 0.5f + shakeY
            val minDim = min(w, h)
            val pulseMult = 1f + beatEnergy * (p.beatPulseScale - 1f) * 0.42f
            val baseRadius = minDim * 0.205f * p.scale * pulseMult
            val maxBarLen = minDim * 0.195f * p.scale * pulseMult

            // Optional Architectural Reference Grid
            if (p.showGrid) {
                gridPaint.color = Color.argb(34, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                val rings = 4
                for (rIdx in 1..rings) {
                    tc.drawCircle(w * 0.5f, h * 0.5f, minDim * 0.11f * rIdx, gridPaint)
                }
                tc.drawLine(0f, h * 0.5f, w, h * 0.5f, gridPaint)
                tc.drawLine(w * 0.5f, 0f, w * 0.5f, h, gridPaint)
            }

            // Configure glow & lineWidth
            val glowPx = p.glow.coerceIn(0f, 32f)
            if (glowPx != lastGlowVal) {
                lastGlowVal = glowPx
                strokePaint.maskFilter = if (glowPx > 0.5f) {
                    BlurMaskFilter(glowPx * dp * 0.6f, BlurMaskFilter.Blur.SOLID)
                } else null
                fillPaint.maskFilter = strokePaint.maskFilter
            }

            // Expanding music-reactive ripple rings
            val iter = ripples.iterator()
            while (iter.hasNext()) {
                val ring = iter.next()
                ring.radius += ring.speed * dt
                ring.alpha -= dt * 0.58f
                if (ring.alpha <= 0.02f || ring.radius > minDim * 0.68f) {
                    iter.remove()
                } else {
                    strokePaint.strokeWidth = ring.stroke
                    strokePaint.color = Color.argb(
                        (ring.alpha * 160).toInt().coerceIn(0, 255),
                        Color.red(fgColor),
                        Color.green(fgColor),
                        Color.blue(fgColor)
                    )
                    tc.drawCircle(cx, cy, ring.radius, strokePaint)
                }
            }

            // Inner reactive continuous ripple contour
            val strokePx = max(1f, p.lineWidth * dp * 0.72f)
            strokePaint.strokeWidth = strokePx * 0.75f
            strokePaint.color = Color.argb(140, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
            wavePath.reset()
            for (i in 0..densityCount) {
                val idx = i % densityCount
                val angle = rotationAngle + (idx.toFloat() / densityCount) * (2f * PI.toFloat())
                val r = baseRadius * (0.86f + smoothBins[idx] * 0.22f)
                val x = cx + cos(angle) * r
                val y = cy + sin(angle) * r
                if (i == 0) wavePath.moveTo(x, y) else wavePath.lineTo(x, y)
            }
            wavePath.close()
            tc.drawPath(wavePath, strokePaint)

            // Radial 128-element frequency rays + Peak Hold Caps
            strokePaint.strokeWidth = strokePx
            for (i in 0 until densityCount) {
                val angle = rotationAngle + (i.toFloat() / densityCount) * (2f * PI.toFloat())
                val cosA = cos(angle)
                val sinA = sin(angle)
                val mag = smoothBins[i]
                val r0 = baseRadius
                val r1 = baseRadius + max(2f * dp, mag * maxBarLen)

                val alpha = (110 + (mag * 145).toInt()).coerceIn(90, 255)
                strokePaint.color = Color.argb(alpha, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                tc.drawLine(cx + cosA * r0, cy + sinA * r0, cx + cosA * r1, cy + sinA * r1, strokePaint)

                if (p.showPeakCaps) {
                    val capR = baseRadius + max(4f * dp, peakCaps[i] * maxBarLen) + 4f * dp
                    fillPaint.color = Color.argb(230, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    tc.drawCircle(cx + cosA * capR, cy + sinA * capR, max(1.4f * dp, strokePx * 0.45f), fillPaint)
                }
            }

            // Center core ring
            strokePaint.strokeWidth = max(1.2f * dp, strokePx * 0.55f)
            strokePaint.color = Color.argb(95, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
            tc.drawCircle(cx, cy, baseRadius * 0.62f, strokePaint)

            canvas.drawBitmap(tb, 0f, 0f, null)
        } else {
            canvas.drawColor(bgColor)
        }

        // Corner HUD info (drawn crisp directly on main canvas, no trail blur)
        if (p.showHud) {
            hudPaint.textSize = 10.5f * dp
            hudPaint.color = Color.argb(195, Color.red(mutedColor), Color.green(mutedColor), Color.blue(mutedColor))
            val pad = 14f * dp
            val lineH = 14f * dp

            // Top-left: FFT & FPS
            canvas.drawText("FFT ${p.fftSize} · ${fpsSmooth.toInt()} FPS", pad, pad + lineH, hudPaint)
            val br = bitrateTextProvider()
            if (br.isNotBlank()) {
                canvas.drawText(br, pad, pad + lineH * 2.1f, hudPaint)
            }

            // Bottom-left: 3-Band live readout
            val bPct = (bassEnergy * 100).toInt().coerceIn(0, 150)
            val mPct = (midEnergy * 100).toInt().coerceIn(0, 150)
            val tPct = (trebleEnergy * 100).toInt().coerceIn(0, 150)
            canvas.drawText("BASS $bPct%  MID $mPct%  TREBLE $tPct%", pad, h - pad, hudPaint)

            // Bottom-right: Density & Gain
            val rightText = "N=${p.density} · ${String.format("%.2fx", p.sensitivity)}"
            val rw = hudPaint.measureText(rightText)
            canvas.drawText(rightText, w - pad - rw, h - pad, hudPaint)
        }
    }
}
