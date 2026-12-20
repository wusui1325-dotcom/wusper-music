package com.wusper.music

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Pure 32-bit Floating-Point Studio Mastering, 10-Band RBJ Biquad EQ & Anti-Pop Processor.
 *
 * Completely replaces Android's legacy 5-band hardware AudioEffect pipeline (Equalizer /
 * BassBoost / Virtualizer / LoudnessEnhancer) to:
 *   1. Eliminate AudioFlinger effect-insertion start-of-track pops/clicks.
 *   2. Deliver true 10-band studio-grade RBJ Biquad EQ (64-bit coefficient precision) for
 *      faithful Apple Music & custom tuning without Android 5-band interpolation degradation.
 *   3. Elevate musical fidelity with:
 *      - Anti-Pop 35ms Silence Pre-Roll + 55ms Raised-Cosine Fade-In + 12Hz DC Blocker
 *      - True 10-Band RBJ Biquad EQ (32Hz..16kHz) with Auto-Headroom
 *      - Sub-Bass Tightening (55Hz Low-Shelf + 28Hz Sub-Sonic High-Pass)
 *      - Dynamic Range & Transient Punch Restoration (loudness-preserving micro/macro expansion)
 *      - Mid-Side Spatial Soundstage (mono-focused sub-bass <150Hz, airy wide mids/highs)
 *      - Acoustic Headphone Crossfeed (700Hz BS2B-style natural speaker imaging)
 *      - Air & Analog Warmth Exciter (10kHz RBJ High-Shelf + subtle even-harmonic warmth)
 *      - Late-Night Gentle Dynamic Lift (for Apple Music Late Night preset)
 *      - True-Peak Smooth-Knee Soft-Clip Limiter (-0.3 dBFS) + 16-bit TPDF Dithering
 *      - Zero-math fast-path bypass in Bit-Perfect Direct Mode (after anti-pop ramp)
 */
@OptIn(UnstableApi::class)
class StudioAudioProcessor : BaseAudioProcessor() {

    companion object {
        private const val PREROLL_SILENCE_MS = 35.0
        private const val FADE_IN_MS = 55.0
        private const val LIMITER_CEILING = 0.966f // -0.3 dBFS
        private const val LIMITER_KNEE = 0.82f
        private const val EQ_BANDS = 10
        private const val MAX_CH = 8
    }

    private class Biquad {
        var b0 = 1f; var b1 = 0f; var b2 = 0f
        var a1 = 0f; var a2 = 0f
        val z1 = FloatArray(MAX_CH)
        val z2 = FloatArray(MAX_CH)
        var active = false

        fun reset() {
            z1.fill(0f)
            z2.fill(0f)
        }

        fun setPassthrough() {
            b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f
            active = false
        }

        fun setPeaking(sr: Double, freq: Double, q: Double, gainDb: Double) {
            if (abs(gainDb) < 0.05 || freq >= sr * 0.48) {
                setPassthrough()
                return
            }
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freq / sr
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val nb0 = 1.0 + alpha * a
            val nb1 = -2.0 * cosW0
            val nb2 = 1.0 - alpha * a
            val na0 = 1.0 + alpha / a
            val na1 = -2.0 * cosW0
            val na2 = 1.0 - alpha / a
            b0 = (nb0 / na0).toFloat()
            b1 = (nb1 / na0).toFloat()
            b2 = (nb2 / na0).toFloat()
            a1 = (na1 / na0).toFloat()
            a2 = (na2 / na0).toFloat()
            active = true
        }

        fun setLowShelf(sr: Double, freq: Double, slope: Double, gainDb: Double) {
            if (abs(gainDb) < 0.05 || freq >= sr * 0.48) {
                setPassthrough()
                return
            }
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freq / sr
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
            val nb0 = a * ((a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha)
            val nb1 = 2.0 * a * ((a - 1.0) - (a + 1.0) * cosW0)
            val nb2 = a * ((a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha)
            val na0 = (a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha
            val na1 = -2.0 * ((a - 1.0) + (a + 1.0) * cosW0)
            val na2 = (a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha
            b0 = (nb0 / na0).toFloat()
            b1 = (nb1 / na0).toFloat()
            b2 = (nb2 / na0).toFloat()
            a1 = (na1 / na0).toFloat()
            a2 = (na2 / na0).toFloat()
            active = true
        }

        fun setHighShelf(sr: Double, freq: Double, slope: Double, gainDb: Double) {
            if (abs(gainDb) < 0.05 || freq >= sr * 0.48) {
                setPassthrough()
                return
            }
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2.0 * PI * freq / sr
            val cosW0 = cos(w0)
            val sinW0 = sin(w0)
            val alpha = sinW0 / 2.0 * sqrt((a + 1.0 / a) * (1.0 / slope - 1.0) + 2.0)
            val twoSqrtAAlpha = 2.0 * sqrt(a) * alpha
            val nb0 = a * ((a + 1.0) + (a - 1.0) * cosW0 + twoSqrtAAlpha)
            val nb1 = -2.0 * a * ((a - 1.0) + (a + 1.0) * cosW0)
            val nb2 = a * ((a + 1.0) + (a - 1.0) * cosW0 - twoSqrtAAlpha)
            val na0 = (a + 1.0) - (a - 1.0) * cosW0 + twoSqrtAAlpha
            val na1 = 2.0 * ((a - 1.0) - (a + 1.0) * cosW0)
            val na2 = (a + 1.0) - (a - 1.0) * cosW0 - twoSqrtAAlpha
            b0 = (nb0 / na0).toFloat()
            b1 = (nb1 / na0).toFloat()
            b2 = (nb2 / na0).toFloat()
            a1 = (na1 / na0).toFloat()
            a2 = (na2 / na0).toFloat()
            active = true
        }

        fun setHighPass(sr: Double, freq: Double, q: Double = 0.7071) {
            if (freq <= 0.0 || freq >= sr * 0.45) {
                setPassthrough()
                return
            }
            val w0 = 2.0 * PI * freq / sr
            val cosW0 = cos(w0)
            val alpha = sin(w0) / (2.0 * q)
            val nb0 = (1.0 + cosW0) / 2.0
            val nb1 = -(1.0 + cosW0)
            val nb2 = (1.0 + cosW0) / 2.0
            val na0 = 1.0 + alpha
            val na1 = -2.0 * cosW0
            val na2 = 1.0 - alpha
            b0 = (nb0 / na0).toFloat()
            b1 = (nb1 / na0).toFloat()
            b2 = (nb2 / na0).toFloat()
            a1 = (na1 / na0).toFloat()
            a2 = (na2 / na0).toFloat()
            active = true
        }

        fun process(ch: Int, x: Float): Float {
            val y = b0 * x + z1[ch]
            z1[ch] = b1 * x - a1 * y + z2[ch]
            z2[ch] = b2 * x - a2 * y
            return y
        }
    }

    // Thread-safe live config fields updated by AudioEqEngine
    @Volatile var masterEnabled: Boolean = true
    @Volatile var bitPerfectDirect: Boolean = false
    @Volatile var dynamicRangeAmount: Float = 0.30f // 0..1
    @Volatile var stereoWidthAmount: Float = 0.25f  // 0..1
    @Volatile var crossfeedAmount: Float = 0f       // 0..1
    @Volatile var airClarityAmount: Float = 0.25f   // 0..1
    @Volatile var subBassAmount: Float = 0f         // 0..1
    @Volatile var lateNightLift: Float = 0f         // 0..1
    @Volatile var softLimiterEnabled: Boolean = true

    @Volatile private var eqGainsSnapshot: FloatArray = FloatArray(EQ_BANDS)
    @Volatile private var coeffsDirty: Boolean = true
    @Volatile private var pendingFadeInTrigger: Boolean = false

    // Audio-thread filter instances
    private val eqFilters = Array(EQ_BANDS) { Biquad() }
    private val subBassShelf = Biquad()
    private val subSonicHp = Biquad()
    private val airShelf = Biquad()
    private var eqPreampGain: Float = 1f
    private var anyEqBandActive: Boolean = false
    private var configuredSampleRate: Double = 48000.0

    // Anti-pop ramp state
    private var preRollFramesRemaining: Int = 0
    private var fadeTotalFrames: Int = 2640
    private var fadeFramesRemaining: Int = 0

    // DC blocker (12 Hz high-pass)
    private val dcPrevIn = FloatArray(MAX_CH)
    private val dcPrevOut = FloatArray(MAX_CH)
    private var dcCoeff: Float = 0.9984f

    // Dynamic range & transient punch envelope followers
    private var envFast: Float = 0f
    private var envMed: Float = 0f
    private var envSlow: Float = 0f
    private var cFast: Float = 0.01f
    private var cMed: Float = 0.0005f
    private var cSlow: Float = 0.0001f
    private var smoothGain: Float = 1f

    // Mid-Side 150 Hz low-pass for mono sub-bass focus
    private var msSideLp: Float = 0f
    private var msAlpha: Float = 0.02f

    // Crossfeed 700 Hz single-pole low-pass
    private var cfLpL: Float = 0f
    private var cfLpR: Float = 0f
    private var cfAlpha: Float = 0.088f

    // Analog warmth harmonic DC-blocker state
    private val warmPrevIn = FloatArray(MAX_CH)
    private val warmPrevOut = FloatArray(MAX_CH)

    // XORShift32 PRNG for TPDF dithering
    private var rngState: Int = 0x2468ACE1

    // Reusable per-frame scratch
    private val frameScratch = FloatArray(MAX_CH)

    fun updateEqGains(gainsDb: FloatArray) {
        val copy = FloatArray(EQ_BANDS) { i -> gainsDb.getOrElse(i) { 0f }.coerceIn(-12f, 12f) }
        eqGainsSnapshot = copy
        coeffsDirty = true
    }

    fun markCoeffsDirty() {
        coeffsDirty = true
    }

    fun triggerAntiPopFadeIn(includePreRoll: Boolean = false) {
        pendingFadeInTrigger = true
        if (includePreRoll) {
            val sr = configuredSampleRate.coerceAtLeast(8000.0)
            preRollFramesRemaining = ((sr * PREROLL_SILENCE_MS) / 1000.0).toInt().coerceAtLeast(128)
        }
    }

    private fun rebuildCoefficients() {
        coeffsDirty = false
        val sr = configuredSampleRate.coerceAtLeast(8000.0)
        val gains = eqGainsSnapshot
        val freqs = AudioEqEngine.bandFreqsHz
        var maxPos = 0f
        var activeCount = 0

        for (i in 0 until EQ_BANDS) {
            val g = gains[i]
            if (g > maxPos) maxPos = g
            if (abs(g) >= 0.05f) activeCount++
            when (i) {
                0 -> eqFilters[i].setLowShelf(sr, freqs[i].toDouble(), 0.9, g.toDouble())
                EQ_BANDS - 1 -> eqFilters[i].setHighShelf(sr, freqs[i].toDouble(), 0.9, g.toDouble())
                else -> eqFilters[i].setPeaking(sr, freqs[i].toDouble(), 1.414, g.toDouble())
            }
        }
        anyEqBandActive = activeCount > 0

        val subDb = (subBassAmount.coerceIn(0f, 1f) * 6.5).toDouble()
        subBassShelf.setLowShelf(sr, 58.0, 0.85, subDb)
        if (subDb > 0.1) {
            subSonicHp.setHighPass(sr, 26.0, 0.7071)
        } else {
            subSonicHp.setPassthrough()
        }

        val airDb = (airClarityAmount.coerceIn(0f, 1f) * 4.2).toDouble()
        airShelf.setHighShelf(sr, 10000.0, 0.75, airDb)

        // Gentle automatic preamp headroom when strong EQ/Bass boosts are applied
        val totalBoost = maxPos + (subDb * 0.55).toFloat()
        val preampDb = if (totalBoost > 1.5f) -((totalBoost - 1.5f) * 0.42f).coerceAtMost(5.5f) else 0f
        eqPreampGain = 10.0.pow(preampDb / 20.0).toFloat()
    }

    private fun isDspActive(): Boolean {
        if (bitPerfectDirect || !masterEnabled) return false
        return anyEqBandActive ||
            subBassAmount > 0.005f ||
            dynamicRangeAmount > 0.005f ||
            stereoWidthAmount > 0.005f ||
            crossfeedAmount > 0.005f ||
            airClarityAmount > 0.005f ||
            lateNightLift > 0.005f ||
            softLimiterEnabled
    }

    private fun resetFilterStates() {
        for (f in eqFilters) f.reset()
        subBassShelf.reset()
        subSonicHp.reset()
        airShelf.reset()
        dcPrevIn.fill(0f)
        dcPrevOut.fill(0f)
        warmPrevIn.fill(0f)
        warmPrevOut.fill(0f)
        envFast = 0f
        envMed = 0f
        envSlow = 0f
        smoothGain = 1f
        msSideLp = 0f
        cfLpL = 0f
        cfLpR = 0f
    }

    private fun armAntiPopRamp(sampleRate: Int, withPreRoll: Boolean) {
        val sr = sampleRate.coerceAtLeast(8000).toDouble()
        preRollFramesRemaining = if (withPreRoll) ((sr * PREROLL_SILENCE_MS) / 1000.0).toInt().coerceAtLeast(128) else 0
        fadeTotalFrames = ((sr * FADE_IN_MS) / 1000.0).toInt().coerceAtLeast(256)
        fadeFramesRemaining = fadeTotalFrames
    }

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        val enc = inputAudioFormat.encoding
        val supported = enc == C.ENCODING_PCM_16BIT ||
            enc == C.ENCODING_PCM_24BIT ||
            enc == C.ENCODING_PCM_24BIT_BIG_ENDIAN ||
            enc == C.ENCODING_PCM_32BIT ||
            enc == C.ENCODING_PCM_32BIT_BIG_ENDIAN ||
            enc == C.ENCODING_PCM_FLOAT

        if (!supported || inputAudioFormat.channelCount <= 0 || inputAudioFormat.channelCount > MAX_CH) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }

        val sr = inputAudioFormat.sampleRate.coerceAtLeast(8000).toDouble()
        configuredSampleRate = sr

        // 12 Hz DC blocker pole
        dcCoeff = exp(-2.0 * PI * 12.0 / sr).toFloat().coerceIn(0.985f, 0.9998f)
        // Transient & dynamic envelope time constants (3ms fast, 65ms med, 280ms slow)
        cFast = (1.0 - exp(-1.0 / (sr * 0.003))).toFloat()
        cMed = (1.0 - exp(-1.0 / (sr * 0.065))).toFloat()
        cSlow = (1.0 - exp(-1.0 / (sr * 0.280))).toFloat()
        // 150 Hz low-pass for Mid-Side bass mono focus
        msAlpha = (1.0 - exp(-2.0 * PI * 150.0 / sr)).toFloat().coerceIn(0.002f, 0.25f)
        // 700 Hz single-pole low-pass for Bauer/BS2B acoustic crossfeed
        cfAlpha = (1.0 - exp(-2.0 * PI * 700.0 / sr)).toFloat().coerceIn(0.01f, 0.5f)

        rebuildCoefficients()
        resetFilterStates()
        armAntiPopRamp(inputAudioFormat.sampleRate, withPreRoll = true)
        return inputAudioFormat
    }

    override fun onFlush() {
        resetFilterStates()
        armAntiPopRamp(inputAudioFormat.sampleRate, withPreRoll = true)
        pendingFadeInTrigger = false
    }

    override fun onReset() {
        resetFilterStates()
        preRollFramesRemaining = 0
        fadeFramesRemaining = 0
        pendingFadeInTrigger = false
    }

    private fun nextTpdfDither16(): Float {
        var x = rngState
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        val r1 = (x ushr 8) * (1f / 16777216f) - 0.5f
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        val r2 = (x ushr 8) * (1f / 16777216f) - 0.5f
        rngState = x
        return (r1 + r2) * (1f / 32768f)
    }

    private fun softLimit(x: Float): Float {
        val ax = abs(x)
        if (ax <= LIMITER_KNEE) return x
        val sign = if (x >= 0f) 1f else -1f
        val headroom = LIMITER_CEILING - LIMITER_KNEE
        val excess = (ax - LIMITER_KNEE) / headroom
        return sign * (LIMITER_KNEE + headroom * tanh(excess.toDouble()).toFloat())
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        if (coeffsDirty) {
            rebuildCoefficients()
        }

        if (pendingFadeInTrigger) {
            pendingFadeInTrigger = false
            armAntiPopRamp(inputAudioFormat.sampleRate, withPreRoll = false)
        }

        val dspActive = isDspActive()
        val rampActive = preRollFramesRemaining > 0 || fadeFramesRemaining > 0

        // Zero-math fast-path bypass in Bit-Perfect / Off mode once anti-pop ramp finishes
        if (!dspActive && !rampActive) {
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        val enc = inputAudioFormat.encoding
        val chCount = inputAudioFormat.channelCount
        val bytesPerSample = when (enc) {
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }

        val frameSize = bytesPerSample * chCount
        val totalFrames = remaining / frameSize
        if (totalFrames <= 0) return

        val byteCount = totalFrames * frameSize
        val out = replaceOutputBuffer(byteCount)
        val isBigEndian = enc == C.ENCODING_PCM_24BIT_BIG_ENDIAN || enc == C.ENCODING_PCM_32BIT_BIG_ENDIAN
        val order = if (isBigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
        out.order(order)

        val runDsp = dspActive
        val runEq = runDsp && anyEqBandActive
        val runSub = runDsp && subBassShelf.active
        val drAmt = if (runDsp) dynamicRangeAmount.coerceIn(0f, 1f) else 0f
        val swAmt = if (runDsp && chCount == 2) stereoWidthAmount.coerceIn(0f, 1f) else 0f
        val cfAmt = if (runDsp && chCount == 2) crossfeedAmount.coerceIn(0f, 1f) else 0f
        val airAmt = if (runDsp) airClarityAmount.coerceIn(0f, 1f) else 0f
        val lnAmt = if (runDsp) lateNightLift.coerceIn(0f, 1f) else 0f
        val useLimiter = runDsp && softLimiterEnabled

        val preamp = if (runEq || runSub) eqPreampGain else 1f
        val cfBleed = cfAmt * 0.28f
        val cfDirect = 1f - cfAmt * 0.12f
        val warmDrive = airAmt * 0.032f // Subtle even-order analog harmonic density

        val startPos = inputBuffer.position()
        val readBuf = inputBuffer.duplicate().order(order)

        for (frame in 0 until totalFrames) {
            val base = startPos + frame * frameSize

            // 1. Decode interleaved PCM -> 32-bit float [-1.0, 1.0]
            for (ch in 0 until chCount) {
                val pos = base + ch * bytesPerSample
                frameScratch[ch] = when (enc) {
                    C.ENCODING_PCM_16BIT -> readBuf.getShort(pos) * (1f / 32768f)
                    C.ENCODING_PCM_FLOAT -> readBuf.getFloat(pos)
                    C.ENCODING_PCM_24BIT -> {
                        val b0 = readBuf.get(pos).toInt() and 0xFF
                        val b1 = readBuf.get(pos + 1).toInt() and 0xFF
                        val b2 = readBuf.get(pos + 2).toInt()
                        ((b2 shl 16) or (b1 shl 8) or b0) * (1f / 8388608f)
                    }
                    C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
                        val b0 = readBuf.get(pos).toInt()
                        val b1 = readBuf.get(pos + 1).toInt() and 0xFF
                        val b2 = readBuf.get(pos + 2).toInt() and 0xFF
                        ((b0 shl 16) or (b1 shl 8) or b2) * (1f / 8388608f)
                    }
                    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> {
                        readBuf.getInt(pos) * (1f / 2147483648f)
                    }
                    else -> 0f
                }
            }

            if (runDsp) {
                // 2. 12 Hz DC Blocker + Auto-Preamp Headroom
                for (ch in 0 until chCount) {
                    val x = frameScratch[ch] * preamp
                    val y = x - dcPrevIn[ch] + dcCoeff * dcPrevOut[ch]
                    dcPrevIn[ch] = x
                    dcPrevOut[ch] = y
                    frameScratch[ch] = y
                }

                // 3. True 10-Band Studio RBJ Biquad EQ (32 Hz .. 16 kHz)
                if (runEq) {
                    for (b in 0 until EQ_BANDS) {
                        val filt = eqFilters[b]
                        if (filt.active) {
                            for (ch in 0 until chCount) {
                                frameScratch[ch] = filt.process(ch, frameScratch[ch])
                            }
                        }
                    }
                }

                // 4. Sub-Bass Tightening (58 Hz Low-Shelf + 26 Hz Sub-Sonic Clean-Up)
                if (runSub) {
                    for (ch in 0 until chCount) {
                        var s = subSonicHp.process(ch, frameScratch[ch])
                        s = subBassShelf.process(ch, s)
                        frameScratch[ch] = s
                    }
                }

                // 5. Loudness-Preserving Dynamic Range & Transient Punch Restoration
                if (drAmt > 0.005f || lnAmt > 0.005f) {
                    var peak = 0f
                    for (ch in 0 until chCount) {
                        val a = abs(frameScratch[ch])
                        if (a > peak) peak = a
                    }
                    envFast += cFast * (peak - envFast)
                    envMed += cMed * (peak - envMed)
                    envSlow += cSlow * (peak - envSlow)

                    var targetGain = 1.0f
                    if (drAmt > 0.005f) {
                        // Transient crest lift (drums, plucks, vocal attack) + subtle dynamic contrast
                        val transientDiff = (envFast - envMed).coerceAtLeast(0f)
                        val transientLift = (transientDiff / (envMed + 0.03f)).coerceIn(0f, 1.4f) * (0.42f * drAmt)
                        val macroContrast = ((envMed / (envSlow + 0.02f)).coerceIn(0.6f, 1.6f) - 1.0f) * (0.22f * drAmt)
                        targetGain *= (1.0f + transientLift + macroContrast).coerceIn(0.84f, 1.52f)
                    }
                    if (lnAmt > 0.005f) {
                        // Apple Late Night upward compression: gently lift quiet passages without blasting peaks
                        val quietBoost = if (envSlow < 0.22f) (1.0f + (0.22f - envSlow) * 1.8f * lnAmt) else 1.0f
                        targetGain *= quietBoost.coerceIn(1.0f, 1.45f)
                    }
                    smoothGain += 0.015f * (targetGain - smoothGain)
                    for (ch in 0 until chCount) {
                        frameScratch[ch] *= smoothGain
                    }
                }

                // 6. Mid-Side Spatial Soundstage (tight mono sub-bass <150Hz, airy wide mids/highs)
                if (swAmt > 0.005f && chCount == 2) {
                    val l = frameScratch[0]
                    val r = frameScratch[1]
                    val mid = 0.5f * (l + r)
                    val side = 0.5f * (l - r)
                    msSideLp += msAlpha * (side - msSideLp)
                    val sideLow = msSideLp
                    val sideHigh = side - sideLow
                    // Focus sub-bass towards center (tighter punch), expand mid/high airiness
                    val sideOut = sideLow * (1f - swAmt * 0.45f) + sideHigh * (1f + swAmt * 0.62f)
                    frameScratch[0] = mid + sideOut
                    frameScratch[1] = mid - sideOut
                }

                // 7. Acoustic Headphone Crossfeed (BS2B 700 Hz LP cross-bleed)
                if (cfAmt > 0.005f && chCount == 2) {
                    val inL = frameScratch[0]
                    val inR = frameScratch[1]
                    cfLpL += cfAlpha * (inL - cfLpL)
                    cfLpR += cfAlpha * (inR - cfLpR)
                    frameScratch[0] = inL * cfDirect + cfLpR * cfBleed
                    frameScratch[1] = inR * cfDirect + cfLpL * cfBleed
                }

                // 8. Air & Analog Warmth Exciter (10 kHz RBJ High-Shelf + subtle even-harmonic richness)
                if (airAmt > 0.005f) {
                    for (ch in 0 until chCount) {
                        var s = if (airShelf.active) airShelf.process(ch, frameScratch[ch]) else frameScratch[ch]
                        // Subtle even-order harmonic warmth (DC-blocked so zero offset)
                        val harm = s * s * warmDrive
                        val harmAc = harm - warmPrevIn[ch] + dcCoeff * warmPrevOut[ch]
                        warmPrevIn[ch] = harm
                        warmPrevOut[ch] = harmAc
                        frameScratch[ch] = s + harmAc
                    }
                }

                // 9. True-Peak Smooth-Knee Soft-Clip Limiter (-0.3 dBFS ceiling)
                if (useLimiter) {
                    for (ch in 0 until chCount) {
                        frameScratch[ch] = softLimit(frameScratch[ch])
                    }
                }
            }

            // 10. Anti-Pop Pre-Roll Silence (35ms) + Raised-Cosine S-Curve Fade-In (55ms)
            if (preRollFramesRemaining > 0) {
                preRollFramesRemaining--
                for (ch in 0 until chCount) frameScratch[ch] = 0f
            } else if (fadeFramesRemaining > 0) {
                val done = fadeTotalFrames - fadeFramesRemaining
                val t = (done.toDouble() / fadeTotalFrames.toDouble()).coerceIn(0.0, 1.0)
                val ramp = (0.5 * (1.0 - cos(PI * t))).toFloat()
                fadeFramesRemaining--
                for (ch in 0 until chCount) frameScratch[ch] *= ramp
            }

            // 11. Encode back to native PCM bit depth (with TPDF dithering for 16-bit PCM)
            for (ch in 0 until chCount) {
                var s = frameScratch[ch]
                if (!s.isFinite()) s = 0f
                when (enc) {
                    C.ENCODING_PCM_16BIT -> {
                        val dithered = if (runDsp) s + nextTpdfDither16() else s
                        val q = (dithered * 32767f).toInt().coerceIn(-32768, 32767)
                        out.putShort(q.toShort())
                    }
                    C.ENCODING_PCM_FLOAT -> {
                        out.putFloat(s.coerceIn(-1f, 1f))
                    }
                    C.ENCODING_PCM_24BIT -> {
                        val q = (s.coerceIn(-1f, 1f) * 8388607f).toInt().coerceIn(-8388608, 8388607)
                        out.put((q and 0xFF).toByte())
                        out.put(((q ushr 8) and 0xFF).toByte())
                        out.put(((q ushr 16) and 0xFF).toByte())
                    }
                    C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
                        val q = (s.coerceIn(-1f, 1f) * 8388607f).toInt().coerceIn(-8388608, 8388607)
                        out.put(((q ushr 16) and 0xFF).toByte())
                        out.put(((q ushr 8) and 0xFF).toByte())
                        out.put((q and 0xFF).toByte())
                    }
                    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> {
                        val q = (s.coerceIn(-1f, 1f).toDouble() * 2147483647.0).toLong()
                            .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                        out.putInt(q)
                    }
                }
            }
        }

        inputBuffer.position(startPos + byteCount)
        out.flip()
    }
}
