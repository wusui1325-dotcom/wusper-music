package com.wusper.music

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

class AudioRippleVisualizerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var isPlayingProvider: () -> Boolean = { false }
    var bitrateTextProvider: () -> String = { "" }

    private var active = false
    private var consumerRegistered = false
    private var trailBitmap: Bitmap? = null
    private var trailCanvas: Canvas? = null
    private var lastBgColor: Int = 0

    private var fftBufReal = FloatArray(4096)
    private var fftBufImag = FloatArray(4096)
    private var sampleBuf = FloatArray(4096)
    private var hannWindow = FloatArray(4096)
    private var lastFftSize = 0

    private var smoothBins = FloatArray(128)
    private var peakCaps = FloatArray(128)
    private var peakHoldTimer = FloatArray(128)

    private var rotationAngle = 0f
    private var beatEnergy = 0f
    private var prevBass = 0f
    private var bassAvg = 0.08f
    private var lastBeatSpawnMs = 0L
    private var lastFrameMs = SystemClock.uptimeMillis()
    private var fpsSmooth = 60f
    private var lastGlowVal = -1f

    private data class RippleRing(
        var radius: Float,
        var alpha: Float,
        var speed: Float,
        var stroke: Float
    )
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
    private val outerWavePath = Path()
    private val innerWavePath = Path()
    private val oscPath = Path()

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
            if (!consumerRegistered) {
                AudioVisualizerBus.registerConsumer()
                consumerRegistered = true
            }
            if (trailBitmap == null && width > 0 && height > 0) {
                trailBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                trailCanvas = Canvas(trailBitmap!!)
                val bgColor = ContextCompat.getColor(context, R.color.surface_2)
                lastBgColor = bgColor
                trailCanvas?.drawColor(bgColor)
            }
            lastFrameMs = SystemClock.uptimeMillis()
            postOnAnimation(tickRunnable)
        } else {
            if (consumerRegistered) {
                AudioVisualizerBus.unregisterConsumer()
                consumerRegistered = false
            }
            // Free offscreen trail bitmap memory when backgrounded or in cover-art mode
            trailBitmap?.recycle()
            trailBitmap = null
            trailCanvas = null
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (active) {
            if (!consumerRegistered) {
                AudioVisualizerBus.registerConsumer()
                consumerRegistered = true
            }
            removeCallbacks(tickRunnable)
            postOnAnimation(tickRunnable)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(tickRunnable)
        if (consumerRegistered) {
            AudioVisualizerBus.unregisterConsumer()
            consumerRegistered = false
        }
        active = false
        trailBitmap?.recycle()
        trailBitmap = null
        trailCanvas = null
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        trailBitmap?.recycle()
        if (active && w > 0 && h > 0) {
            trailBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            trailCanvas = Canvas(trailBitmap!!)
            val bgColor = ContextCompat.getColor(context, R.color.surface_2)
            lastBgColor = bgColor
            trailCanvas?.drawColor(bgColor)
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

    private fun buildSmoothClosedWavePath(
        path: Path,
        cx: Float,
        cy: Float,
        count: Int,
        radiusForIndex: (Int) -> Float
    ) {
        path.reset()
        if (count < 3) return
        val step = (2.0 * PI / count).toFloat()

        fun px(idx: Int): Float {
            val k = ((idx % count) + count) % count
            val ang = rotationAngle + k * step
            return cx + cos(ang) * radiusForIndex(k)
        }
        fun py(idx: Int): Float {
            val k = ((idx % count) + count) % count
            val ang = rotationAngle + k * step
            return cy + sin(ang) * radiusForIndex(k)
        }

        val xLast = px(count - 1)
        val yLast = py(count - 1)
        val x0 = px(0)
        val y0 = py(0)
        path.moveTo((xLast + x0) * 0.5f, (yLast + y0) * 0.5f)
        for (i in 0 until count) {
            val xCur = px(i)
            val yCur = py(i)
            val xNext = px(i + 1)
            val yNext = py(i + 1)
            path.quadTo(xCur, yCur, (xCur + xNext) * 0.5f, (yCur + yNext) * 0.5f)
        }
        path.close()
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

        if (lastBgColor != bgColor && trailCanvas != null) {
            lastBgColor = bgColor
            trailCanvas?.drawColor(bgColor)
        }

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
        val smooth = p.smoothing.coerceIn(0f, 0.96f)

        var bassEnergy = 0f
        var midEnergy = 0f
        var trebleEnergy = 0f

        if (hasAudio) {
            // Apply Hann window to genuine contiguous PCM samples
            for (i in 0 until fftN) {
                fftBufReal[i] = sampleBuf[i] * hannWindow[i]
                fftBufImag[i] = 0f
            }
            computeRadix2Fft(fftBufReal, fftBufImag, fftN)

            val sr = AudioVisualizerBus.livePcmSampleRate.coerceAtLeast(8000).toFloat()
            val halfN = fftN / 2
            val invN = 2.0f / fftN
            val gain = p.sensitivity.coerceIn(0.2f, 4.0f)

            val minFreq = 24f
            val maxFreq = min(16000f, sr * 0.46f)
            val freqRatio = (maxFreq / minFreq).toDouble()

            var bSum = 0f; var bCnt = 0
            var mSum = 0f; var mCnt = 0
            var tSum = 0f; var tCnt = 0

            // True logarithmic frequency mapping + dBFS perceptual scaling (no fake curves)
            val minDb = -76f
            val maxDb = -14f
            val dbSpan = maxDb - minDb

            for (i in 0 until densityCount) {
                val frac0 = i.toDouble() / densityCount
                val frac1 = (i + 1.0) / densityCount
                val f0 = (minFreq * freqRatio.pow(frac0)).toFloat()
                val f1 = (minFreq * freqRatio.pow(frac1)).toFloat()
                val fCenter = sqrt(f0 * f1)

                val binStart = ((f0 * fftN) / sr).toInt().coerceIn(1, halfN - 1)
                val binEnd = ((f1 * fftN) / sr).toInt().coerceIn(binStart, halfN - 1)

                var sumSq = 0f
                var maxMag = 0f
                val span = (binEnd - binStart + 1).coerceAtLeast(1)
                for (b in binStart..binEnd) {
                    val mag = hypot(fftBufReal[b].toDouble(), fftBufImag[b].toDouble()).toFloat() * invN
                    sumSq += mag * mag
                    if (mag > maxMag) maxMag = mag
                }
                val rmsMag = sqrt(sumSq / span)
                // Blend RMS & peak for musical responsiveness
                val effMag = rmsMag * 0.65f + maxMag * 0.35f
                val db = if (effMag > 1e-7f) (20f * log10(effMag)) else -140f
                // Subtle perceptual high-frequency tilt (+2.5 dB per octave above 250 Hz)
                val octAbove = if (fCenter > 250f) (ln(fCenter / 250f) / ln(2f)) else 0f
                val normDb = ((db + octAbove * 2.2f - minDb) / dbSpan).coerceIn(0f, 1.35f)

                val bandWeight = when {
                    fCenter < 250f -> p.bassWeight
                    fCenter < 2500f -> p.midWeight
                    else -> p.trebleWeight
                }
                val target = (normDb * gain * bandWeight).coerceIn(0f, 1.5f)
                smoothBins[i] = smoothBins[i] * smooth + target * (1f - smooth)

                when {
                    fCenter < 250f -> { bSum += smoothBins[i]; bCnt++ }
                    fCenter < 2500f -> { mSum += smoothBins[i]; mCnt++ }
                    else -> { tSum += smoothBins[i]; tCnt++ }
                }

                if (smoothBins[i] >= peakCaps[i]) {
                    peakCaps[i] = smoothBins[i]
                    peakHoldTimer[i] = 0.24f
                } else {
                    peakHoldTimer[i] -= dt
                    if (peakHoldTimer[i] <= 0f) {
                        peakCaps[i] = max(smoothBins[i], peakCaps[i] - dt * 0.65f)
                    }
                }
            }
            bassEnergy = if (bCnt > 0) bSum / bCnt else 0f
            midEnergy = if (mCnt > 0) mSum / mCnt else 0f
            trebleEnergy = if (tCnt > 0) tSum / tCnt else 0f
        } else {
            // ZERO FAKE WAVES: cleanly decay to 0 when paused or silent
            for (i in 0 until densityCount) {
                smoothBins[i] *= smooth
                if (smoothBins[i] < 0.002f) smoothBins[i] = 0f
                peakCaps[i] = max(smoothBins[i], peakCaps[i] - dt * 0.75f)
            }
            bassEnergy = 0f
            midEnergy = 0f
            trebleEnergy = 0f
        }

        // True bass spectral-flux onset detection for beat pulse, micro-shake & shockwave ripples
        bassAvg = bassAvg * 0.92f + bassEnergy * 0.08f
        val bassFlux = bassEnergy - prevBass
        prevBass = bassEnergy
        if (hasAudio && bassEnergy > max(0.28f, bassAvg * 1.16f) && bassFlux > 0.032f && (now - lastBeatSpawnMs) > 130L) {
            lastBeatSpawnMs = now
            beatEnergy = min(1f, beatEnergy + (0.45f + bassFlux * 2.2f))
            if (ripples.size < 14) {
                ripples.add(
                    RippleRing(
                        radius = min(w, h) * 0.19f * p.scale,
                        alpha = (0.55f + bassEnergy * 0.35f).coerceIn(0.4f, 0.92f),
                        speed = min(w, h) * (0.26f + bassEnergy * 0.28f),
                        stroke = max(1f, p.lineWidth * dp * 0.55f)
                    )
                )
            }
        }
        beatEnergy = max(0f, beatEnergy - dt * 3.4f)
        if (hasAudio) {
            rotationAngle += p.rotationSpeed * dt * (1f + beatEnergy * 0.75f)
        }

        // Render onto offscreen trail buffer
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

            val shakeAmp = beatEnergy * p.beatShake * 4.0f * dp
            val shakeX = if (shakeAmp > 0.15f) (Random.nextFloat() * 2f - 1f) * shakeAmp else 0f
            val shakeY = if (shakeAmp > 0.15f) (Random.nextFloat() * 2f - 1f) * shakeAmp else 0f

            val cx = w * 0.5f + shakeX
            val cy = h * 0.5f + shakeY
            val minDim = min(w, h)
            val pulseMult = 1f + beatEnergy * (p.beatPulseScale - 1f) * 0.48f
            val baseRadius = minDim * 0.20f * p.scale * pulseMult
            val maxBarLen = minDim * 0.21f * p.scale * pulseMult

            // Optional Architectural Reference Grid
            if (p.showGrid) {
                gridPaint.color = Color.argb(34, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                for (rIdx in 1..4) {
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
                    BlurMaskFilter(glowPx * dp * 0.65f, BlurMaskFilter.Blur.SOLID)
                } else null
                fillPaint.maskFilter = strokePaint.maskFilter
            }

            // 1. Beat-triggered expanding shockwave ripple rings
            val iter = ripples.iterator()
            while (iter.hasNext()) {
                val ring = iter.next()
                ring.radius += ring.speed * dt
                ring.alpha -= dt * 0.62f
                if (ring.alpha <= 0.02f || ring.radius > minDim * 0.72f) {
                    iter.remove()
                } else {
                    strokePaint.strokeWidth = ring.stroke
                    strokePaint.color = Color.argb(
                        (ring.alpha * 175).toInt().coerceIn(0, 255),
                        Color.red(fgColor),
                        Color.green(fgColor),
                        Color.blue(fgColor)
                    )
                    tc.drawCircle(cx, cy, ring.radius, strokePaint)
                }
            }

            val strokePx = max(1f, p.lineWidth * dp * 0.72f)
            when (p.visualStyle) {
                1 -> {
                    // Style 1: HORIZON — Mirrored Architectural Spectrum Bars + Live PCM Waveform Ribbon
                    val padX = w * 0.08f
                    val usableW = (w - padX * 2f).coerceAtLeast(40f)
                    val barCount = densityCount.coerceAtMost(96)
                    val stepX = usableW / barCount
                    val maxHalfH = h * 0.28f * p.scale * pulseMult
                    val midY = cy

                    // Subtle horizon axis
                    strokePaint.strokeWidth = 1f * dp
                    strokePaint.color = Color.argb(55, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    tc.drawLine(padX, midY, w - padX, midY, strokePaint)

                    strokePaint.strokeWidth = max(1.2f * dp, min(stepX * 0.55f, strokePx * 1.15f))
                    for (i in 0 until barCount) {
                        // Symmetrical center-out bass-to-treble layout
                        val mirror = abs((i - barCount / 2f) / (barCount / 2f))
                        val binIdx = (mirror * (densityCount - 1)).toInt().coerceIn(0, densityCount - 1)
                        val mag = smoothBins[binIdx]
                        val barH = max(1.5f * dp, mag * maxHalfH)
                        val x = padX + (i + 0.5f) * stepX + shakeX * 0.4f
                        val alpha = (95 + (mag * 160).toInt()).coerceIn(85, 255)
                        strokePaint.color = Color.argb(alpha, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                        tc.drawLine(x, midY - barH, x, midY + barH, strokePaint)

                        if (p.showPeakCaps && peakCaps[binIdx] > 0.015f) {
                            val capY = peakCaps[binIdx] * maxHalfH + 4.5f * dp
                            fillPaint.color = Color.argb(235, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                            val rCap = max(1.3f * dp, strokePx * 0.42f)
                            tc.drawCircle(x, midY - capY, rCap, fillPaint)
                            tc.drawCircle(x, midY + capY, rCap, fillPaint)
                        }
                    }

                    // Live PCM oscilloscope ribbon across the horizon
                    val oscPts = 128
                    oscPath.reset()
                    val ribbonAmp = h * 0.14f * p.sensitivity.coerceIn(0.4f, 2.0f)
                    for (i in 0 until oscPts) {
                        val x = padX + (i.toFloat() / (oscPts - 1)) * usableW
                        val sVal = if (hasAudio) sampleBuf[(i * fftN) / oscPts] else 0f
                        val y = midY + sVal * ribbonAmp
                        if (i == 0) oscPath.moveTo(x, y) else oscPath.lineTo(x, y)
                    }
                    strokePaint.strokeWidth = max(1.2f * dp, strokePx * 0.6f)
                    strokePaint.color = Color.argb(if (hasAudio) 200 else 75, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    tc.drawPath(oscPath, strokePaint)
                }

                2 -> {
                    // Style 2: ORBITAL — 3-Band Concentric Harmonic Orbits + Live PCM Mandala Core
                    val bassR = baseRadius * (1.28f + bassEnergy * 0.35f)
                    val midR = baseRadius * (0.96f + midEnergy * 0.28f)
                    val trebleR = baseRadius * (0.68f + trebleEnergy * 0.22f)

                    // Outer Bass smooth wave orbit
                    strokePaint.strokeWidth = max(1.5f * dp, strokePx * 0.95f)
                    strokePaint.color = Color.argb((120 + (bassEnergy * 135).toInt()).coerceIn(95, 255), Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    buildSmoothClosedWavePath(outerWavePath, cx, cy, densityCount) { idx ->
                        val bIdx = (idx % max(1, densityCount / 3))
                        bassR + smoothBins[bIdx] * maxBarLen * 0.65f
                    }
                    tc.drawPath(outerWavePath, strokePaint)

                    // Middle Mid-band smooth wave orbit (counter-rotated)
                    strokePaint.strokeWidth = max(1.1f * dp, strokePx * 0.72f)
                    strokePaint.color = Color.argb((105 + (midEnergy * 140).toInt()).coerceIn(85, 240), Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    buildSmoothClosedWavePath(innerWavePath, cx, cy, densityCount) { idx ->
                        val mStart = densityCount / 4
                        val mSpan = max(1, densityCount / 2)
                        val mIdx = (mStart + (idx % mSpan)).coerceIn(0, densityCount - 1)
                        midR + smoothBins[mIdx] * maxBarLen * 0.55f
                    }
                    tc.drawPath(innerWavePath, strokePaint)

                    // Orbital peak dots around treble ring
                    if (p.showPeakCaps) {
                        val step = max(1, densityCount / 48)
                        var idx = 0
                        while (idx < densityCount) {
                            val angle = -rotationAngle * 1.6f + (idx.toFloat() / densityCount) * (2f * PI.toFloat())
                            val r = trebleR + peakCaps[idx] * maxBarLen * 0.42f
                            fillPaint.color = Color.argb((110 + (peakCaps[idx] * 145).toInt()).coerceIn(90, 255), Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                            tc.drawCircle(cx + cos(angle) * r, cy + sin(angle) * r, max(1.4f * dp, strokePx * 0.48f), fillPaint)
                            idx += step
                        }
                    }

                    // Live PCM dense oscilloscope core
                    val oscPts = 128
                    val oscAmp = trebleR * 0.42f * p.sensitivity.coerceIn(0.4f, 2.0f)
                    oscPath.reset()
                    for (i in 0..oscPts) {
                        val idx = i % oscPts
                        val angle = rotationAngle * 2f + (idx.toFloat() / oscPts) * (2f * PI.toFloat())
                        val sVal = if (hasAudio) sampleBuf[(idx * fftN) / oscPts] else 0f
                        val r = trebleR * 0.72f + sVal * oscAmp
                        val x = cx + cos(angle) * r
                        val y = cy + sin(angle) * r
                        if (i == 0) oscPath.moveTo(x, y) else oscPath.lineTo(x, y)
                    }
                    oscPath.close()
                    strokePaint.strokeWidth = max(1.1f * dp, strokePx * 0.62f)
                    strokePaint.color = Color.argb(if (hasAudio) 215 else 80, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    tc.drawPath(oscPath, strokePaint)
                }

                3 -> {
                    // Style 3: WAVEFORM — Dual-Layer Precision Time-Domain Oscilloscope + Bass Energy Envelope
                    val padX = w * 0.06f
                    val usableW = (w - padX * 2f).coerceAtLeast(40f)
                    val pts = densityCount.coerceIn(64, 256)
                    val ampMain = h * 0.28f * p.scale * p.sensitivity.coerceIn(0.4f, 2.2f) * pulseMult

                    // Subtle center baseline
                    strokePaint.strokeWidth = 1f * dp
                    strokePaint.color = Color.argb(45, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    tc.drawLine(padX, cy, w - padX, cy, strokePaint)

                    // Background harmonic FFT envelope wave
                    outerWavePath.reset()
                    for (i in 0 until pts) {
                        val x = padX + (i.toFloat() / (pts - 1)) * usableW
                        val mag = smoothBins[i % densityCount]
                        val y = cy - mag * h * 0.22f * p.scale
                        if (i == 0) outerWavePath.moveTo(x, y) else outerWavePath.lineTo(x, y)
                    }
                    strokePaint.strokeWidth = max(1f, strokePx * 0.52f)
                    strokePaint.color = Color.argb(105, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    tc.drawPath(outerWavePath, strokePaint)

                    // Mirror lower FFT envelope wave
                    innerWavePath.reset()
                    for (i in 0 until pts) {
                        val x = padX + (i.toFloat() / (pts - 1)) * usableW
                        val mag = smoothBins[i % densityCount]
                        val y = cy + mag * h * 0.22f * p.scale
                        if (i == 0) innerWavePath.moveTo(x, y) else innerWavePath.lineTo(x, y)
                    }
                    tc.drawPath(innerWavePath, strokePaint)

                    // Primary crisp raw PCM oscilloscope curve
                    oscPath.reset()
                    for (i in 0 until pts) {
                        val x = padX + (i.toFloat() / (pts - 1)) * usableW
                        val sVal = if (hasAudio) sampleBuf[(i * fftN) / pts] else 0f
                        val y = cy + sVal * ampMain
                        if (i == 0) oscPath.moveTo(x, y) else oscPath.lineTo(x, y)
                    }
                    strokePaint.strokeWidth = max(1.4f * dp, strokePx * 0.95f)
                    strokePaint.color = Color.argb(if (hasAudio) 245 else 90, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    tc.drawPath(oscPath, strokePaint)

                    if (p.showPeakCaps && hasAudio) {
                        val step = max(1, pts / 32)
                        var i = 0
                        while (i < pts) {
                            val x = padX + (i.toFloat() / (pts - 1)) * usableW
                            val yOff = peakCaps[i % densityCount] * h * 0.22f * p.scale + 5f * dp
                            fillPaint.color = Color.argb(210, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                            val r = max(1.2f * dp, strokePx * 0.38f)
                            tc.drawCircle(x, cy - yOff, r, fillPaint)
                            tc.drawCircle(x, cy + yOff, r, fillPaint)
                            i += step
                        }
                    }
                }

                else -> {
                    // Style 0: RADIAL — Fluid Bezier Ripple + 128 Radial FFT Rays + Peak Caps + Live PCM Oscilloscope
                    strokePaint.strokeWidth = max(1.1f * dp, strokePx * 0.85f)
                    strokePaint.color = Color.argb(
                        (95 + (bassEnergy * 115).toInt()).coerceIn(85, 225),
                        Color.red(fgColor),
                        Color.green(fgColor),
                        Color.blue(fgColor)
                    )
                    buildSmoothClosedWavePath(outerWavePath, cx, cy, densityCount) { idx ->
                        baseRadius + smoothBins[idx] * maxBarLen * 0.92f
                    }
                    tc.drawPath(outerWavePath, strokePaint)

                    strokePaint.strokeWidth = max(1f, strokePx * 0.58f)
                    strokePaint.color = Color.argb(120, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                    buildSmoothClosedWavePath(innerWavePath, cx, cy, densityCount) { idx ->
                        val mirrorIdx = (densityCount - 1 - idx)
                        baseRadius * (0.84f - smoothBins[mirrorIdx] * 0.14f)
                    }
                    tc.drawPath(innerWavePath, strokePaint)

                    strokePaint.strokeWidth = strokePx
                    for (i in 0 until densityCount) {
                        val angle = rotationAngle + (i.toFloat() / densityCount) * (2f * PI.toFloat())
                        val cosA = cos(angle)
                        val sinA = sin(angle)
                        val mag = smoothBins[i]
                        val r0 = baseRadius
                        val r1 = baseRadius + max(1.5f * dp, mag * maxBarLen)

                        val alpha = (95 + (mag * 160).toInt()).coerceIn(85, 255)
                        strokePaint.color = Color.argb(alpha, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                        tc.drawLine(cx + cosA * r0, cy + sinA * r0, cx + cosA * r1, cy + sinA * r1, strokePaint)

                        if (p.showPeakCaps && peakCaps[i] > 0.015f) {
                            val capR = baseRadius + peakCaps[i] * maxBarLen + 4.5f * dp
                            fillPaint.color = Color.argb(235, Color.red(fgColor), Color.green(fgColor), Color.blue(fgColor))
                            tc.drawCircle(cx + cosA * capR, cy + sinA * capR, max(1.4f * dp, strokePx * 0.44f), fillPaint)
                        }
                    }

                    val oscRadius = baseRadius * 0.58f
                    val oscAmp = baseRadius * 0.24f * p.sensitivity.coerceIn(0.4f, 2.0f)
                    val oscPoints = 96
                    oscPath.reset()
                    for (i in 0..oscPoints) {
                        val idx = i % oscPoints
                        val angle = (idx.toFloat() / oscPoints) * (2f * PI.toFloat())
                        val sVal = if (hasAudio) sampleBuf[(idx * fftN) / oscPoints] else 0f
                        val r = oscRadius + sVal * oscAmp
                        val x = cx + cos(angle) * r
                        val y = cy + sin(angle) * r
                        if (i == 0) oscPath.moveTo(x, y) else oscPath.lineTo(x, y)
                    }
                    oscPath.close()
                    strokePaint.strokeWidth = max(1f, strokePx * 0.52f)
                    strokePaint.color = Color.argb(
                        if (hasAudio) 175 else 75,
                        Color.red(fgColor),
                        Color.green(fgColor),
                        Color.blue(fgColor)
                    )
                    tc.drawPath(oscPath, strokePaint)
                }
            }

            canvas.drawBitmap(tb, 0f, 0f, null)
        } else {
            canvas.drawColor(bgColor)
        }

        // Corner HUD info (drawn crisp directly on main canvas, no trail blur)
        if (p.showHud) {
            hudPaint.textSize = 10.5f * dp
            hudPaint.color = Color.argb(200, Color.red(mutedColor), Color.green(mutedColor), Color.blue(mutedColor))
            val pad = 14f * dp
            val lineH = 14f * dp

            val styleTag = when (p.visualStyle) { 1 -> "HORIZON"; 2 -> "ORBITAL"; 3 -> "WAVEFORM"; else -> "RADIAL" }
            val liveTag = if (hasAudio) "$styleTag · LIVE" else if (playing) "$styleTag · SYNC" else "$styleTag · PAUSED"
            canvas.drawText("FFT ${p.fftSize} · ${fpsSmooth.toInt()} FPS · $liveTag", pad, pad + lineH, hudPaint)

            val br = bitrateTextProvider()
            val rmsTxt = if (hasAudio) String.format("RMS %.1f dB", AudioVisualizerBus.liveRmsDb) else "RMS -∞ dB"
            val line2 = listOf(br, rmsTxt).filter { it.isNotBlank() }.joinToString(" · ")
            if (line2.isNotBlank()) {
                canvas.drawText(line2, pad, pad + lineH * 2.1f, hudPaint)
            }

            val bPct = (bassEnergy * 100).toInt().coerceIn(0, 150)
            val mPct = (midEnergy * 100).toInt().coerceIn(0, 150)
            val tPct = (trebleEnergy * 100).toInt().coerceIn(0, 150)
            canvas.drawText("BASS $bPct%  MID $mPct%  TREBLE $tPct%", pad, h - pad, hudPaint)

            val rightText = "N=${p.density} · ${String.format("%.2fx", p.sensitivity)}"
            val rw = hudPaint.measureText(rightText)
            canvas.drawText(rightText, w - pad - rw, h - pad, hudPaint)
        }
    }
}
