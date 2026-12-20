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
import kotlin.math.tanh

/**
 * 32-bit Floating-Point Studio Mastering & Anti-Pop AudioProcessor for ExoPlayer.
 *
 * Signal chain (per-sample 32-bit float when DSP is active):
 *   1. Anti-Pop Raised-Cosine Micro Fade-In (18 ms on flush / track start / resume)
 *   2. 5 Hz First-Order DC Blocker (eliminates DC-offset start/stop clicks)
 *   3. Dynamic Range Expander (restores micro/macro transients compressed by loudness-war mastering)
 *   4. Acoustic Headphone Crossfeed (subtle ~700 Hz BS2B-style natural speaker soundstage)
 *   5. Air & Clarity High-Shelf Exciter (~8.5 kHz gentle presence & harmonic air)
 *   6. True-Peak Smooth-Knee Soft-Clip Limiter (-0.3 dBFS ceiling, prevents EQ/DSP clipping)
 *   7. Triangular PDF (TPDF) Dithering when quantizing back to 16-bit PCM
 *
 * Power & Bit-Perfect optimization:
 *   When Bit-Perfect Direct Mode is enabled (or all mastering DSP controls are off) AND the 18 ms
 *   anti-pop ramp has completed, queueInput() takes a zero-math direct byte-copy fast path.
 */
@OptIn(UnstableApi::class)
class StudioAudioProcessor : BaseAudioProcessor() {

    companion object {
        private const val FADE_IN_MS = 18.0
        private const val LIMITER_CEILING = 0.966f // ~ -0.3 dBFS
        private const val LIMITER_KNEE = 0.80f
    }

    // Live thread-safe parameters updated from UI / AudioEqEngine
    @Volatile var bitPerfectDirect: Boolean = false
    @Volatile var dynamicRangeAmount: Float = 0f   // 0.0 .. 1.0
    @Volatile var crossfeedAmount: Float = 0f      // 0.0 .. 1.0
    @Volatile var airClarityAmount: Float = 0f     // 0.0 .. 1.0
    @Volatile var softLimiterEnabled: Boolean = true

    // Pending fade-in request from PlaybackService (e.g., resume from pause or track transition)
    @Volatile private var pendingFadeInTrigger: Boolean = false

    // Internal audio thread state (never touched from UI thread)
    private var fadeTotalFrames: Int = 864
    private var fadeFramesRemaining: Int = 0

    // Per-channel DC blocker state (supports up to 8 channels)
    private val dcPrevIn = FloatArray(8)
    private val dcPrevOut = FloatArray(8)
    private var dcCoeff: Float = 0.9993f

    // Dynamic range expander envelope follower state
    private var envFast: Float = 0f
    private var envSlow: Float = 0f
    private var expAttackCoeff: Float = 0.01f
    private var expReleaseCoeff: Float = 0.0005f
    private var slowCoeff: Float = 0.0001f

    // Crossfeed 700 Hz single-pole low-pass state (L and R)
    private var cfLpL: Float = 0f
    private var cfLpR: Float = 0f
    private var cfAlpha: Float = 0.088f

    // Air high-shelf (~8.5 kHz) 1st-order LP state per channel
    private val airLpState = FloatArray(8)
    private var airAlpha: Float = 0.55f

    // Fast XORShift32 PRNG for TPDF dithering (zero allocation)
    private var rngState: Int = 0x13579BDF

    // Reusable per-frame channel scratch buffer (zero allocation in audio callback)
    private val frameScratch = FloatArray(8)

    fun triggerAntiPopFadeIn() {
        pendingFadeInTrigger = true
    }

    private fun isDspProcessingNeeded(): Boolean {
        if (bitPerfectDirect) return false
        return dynamicRangeAmount > 0.005f ||
            crossfeedAmount > 0.005f ||
            airClarityAmount > 0.005f ||
            softLimiterEnabled
    }

    private fun resetFilterStates() {
        dcPrevIn.fill(0f)
        dcPrevOut.fill(0f)
        envFast = 0f
        envSlow = 0f
        cfLpL = 0f
        cfLpR = 0f
        airLpState.fill(0f)
    }

    private fun armFadeIn(sampleRate: Int) {
        val sr = sampleRate.coerceAtLeast(8000)
        fadeTotalFrames = ((sr * FADE_IN_MS) / 1000.0).toInt().coerceAtLeast(64)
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

        if (!supported || inputAudioFormat.channelCount <= 0 || inputAudioFormat.channelCount > 8) {
            throw UnhandledAudioFormatException(inputAudioFormat)
        }

        val sr = inputAudioFormat.sampleRate.coerceAtLeast(8000).toDouble()
        // 5 Hz DC blocker pole
        dcCoeff = exp(-2.0 * PI * 5.0 / sr).toFloat().coerceIn(0.990f, 0.9999f)
        // Dynamic range expander time constants (4ms fast attack, 85ms musical release, 350ms slow reference)
        expAttackCoeff = (1.0 - exp(-1.0 / (sr * 0.004))).toFloat()
        expReleaseCoeff = (1.0 - exp(-1.0 / (sr * 0.085))).toFloat()
        slowCoeff = (1.0 - exp(-1.0 / (sr * 0.350))).toFloat()
        // 700 Hz single-pole low-pass for Bauer/BS2B acoustic crossfeed
        cfAlpha = (1.0 - exp(-2.0 * PI * 700.0 / sr)).toFloat().coerceIn(0.01f, 0.5f)
        // 8.5 kHz split for air high-shelf exciter
        airAlpha = (1.0 - exp(-2.0 * PI * 8500.0 / sr)).toFloat().coerceIn(0.05f, 0.92f)

        resetFilterStates()
        armFadeIn(inputAudioFormat.sampleRate)
        return inputAudioFormat
    }

    override fun onFlush() {
        resetFilterStates()
        armFadeIn(inputAudioFormat.sampleRate)
        pendingFadeInTrigger = false
    }

    override fun onReset() {
        resetFilterStates()
        fadeFramesRemaining = 0
        pendingFadeInTrigger = false
    }

    private fun nextTpdfDither16(): Float {
        // Two uniform random values in [-0.5, 0.5] -> triangular distribution in [-1.0, 1.0] LSB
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

        if (pendingFadeInTrigger) {
            pendingFadeInTrigger = false
            armFadeIn(inputAudioFormat.sampleRate)
        }

        val dspNeeded = isDspProcessingNeeded()
        val fadeActive = fadeFramesRemaining > 0

        // Fast-path zero-math bypass when Bit-Perfect or DSP off and anti-pop fade-in finished
        if (!dspNeeded && !fadeActive) {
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

        // Snapshot volatile parameters once per buffer for cache locality
        val bp = bitPerfectDirect
        val drAmt = if (bp) 0f else dynamicRangeAmount.coerceIn(0f, 1f)
        val cfAmt = if (bp || chCount != 2) 0f else crossfeedAmount.coerceIn(0f, 1f)
        val airAmt = if (bp) 0f else airClarityAmount.coerceIn(0f, 1f)
        val useLimiter = !bp && softLimiterEnabled

        // Crossfeed bleed gain (up to -4.5 dB low-pass cross-bleed with center attenuation compensation)
        val cfBleed = cfAmt * 0.28f
        val cfDirect = 1f - cfAmt * 0.12f
        // Air shelf boost factor (up to +4.2 dB above 8.5 kHz)
        val airBoost = airAmt * 0.62f

        val startPos = inputBuffer.position()
        val readBuf = inputBuffer.duplicate().order(order)

        for (frame in 0 until totalFrames) {
            val base = startPos + frame * frameSize

            // 1. Decode interleaved PCM frame -> 32-bit float [-1.0, 1.0]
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

            // 2. DC Blocker (5 Hz high-pass) when DSP is active
            if (!bp) {
                for (ch in 0 until chCount) {
                    val x = frameScratch[ch]
                    val y = x - dcPrevIn[ch] + dcCoeff * dcPrevOut[ch]
                    dcPrevIn[ch] = x
                    dcPrevOut[ch] = y
                    frameScratch[ch] = y
                }
            }

            // 3. Dynamic Range Expander (restores micro & macro transient contrast)
            if (drAmt > 0.005f) {
                var peak = 0f
                for (ch in 0 until chCount) {
                    val a = abs(frameScratch[ch])
                    if (a > peak) peak = a
                }
                val coeff = if (peak > envFast) expAttackCoeff else expReleaseCoeff
                envFast += coeff * (peak - envFast)
                envSlow += slowCoeff * (peak - envSlow)

                // Compute crest contrast ratio: boost transients above local average, gently deepen quiet floor
                val ref = envSlow.coerceAtLeast(0.015f)
                val ratio = (envFast / ref).coerceIn(0.35f, 2.5f)
                val targetGain = when {
                    ratio > 1.0f -> 1.0f + (ratio - 1.0f) * (0.48f * drAmt)
                    else -> 1.0f - (1.0f - ratio) * (0.30f * drAmt)
                }.coerceIn(0.68f, 1.55f)

                // Slight automatic headroom scale when DR expansion is high to preserve dynamic peak space
                val headroomScale = 1.0f - 0.14f * drAmt
                val gain = targetGain * headroomScale
                for (ch in 0 until chCount) {
                    frameScratch[ch] *= gain
                }
            }

            // 4. Acoustic Headphone Crossfeed (stereo only, BS2B-style 700 Hz LP cross-bleed)
            if (cfAmt > 0.005f && chCount == 2) {
                val inL = frameScratch[0]
                val inR = frameScratch[1]
                cfLpL += cfAlpha * (inL - cfLpL)
                cfLpR += cfAlpha * (inR - cfLpR)
                frameScratch[0] = inL * cfDirect + cfLpR * cfBleed
                frameScratch[1] = inR * cfDirect + cfLpL * cfBleed
            }

            // 5. Air & Clarity High-Shelf Exciter (> 8.5 kHz gentle harmonic air)
            if (airAmt > 0.005f) {
                for (ch in 0 until chCount) {
                    val x = frameScratch[ch]
                    val lp = airLpState[ch] + airAlpha * (x - airLpState[ch])
                    airLpState[ch] = lp
                    val hp = x - lp
                    frameScratch[ch] = x + hp * airBoost
                }
            }

            // 6. True-Peak Smooth-Knee Soft-Clip Limiter (-0.3 dBFS ceiling)
            if (useLimiter) {
                for (ch in 0 until chCount) {
                    frameScratch[ch] = softLimit(frameScratch[ch])
                }
            }

            // 7. Anti-Pop Raised-Cosine Micro Fade-In (18 ms smooth S-curve)
            if (fadeFramesRemaining > 0) {
                val done = fadeTotalFrames - fadeFramesRemaining
                val t = (done.toDouble() / fadeTotalFrames.toDouble()).coerceIn(0.0, 1.0)
                val ramp = (0.5 * (1.0 - cos(PI * t))).toFloat()
                fadeFramesRemaining--
                for (ch in 0 until chCount) {
                    frameScratch[ch] *= ramp
                }
            }

            // 8. Encode back to native PCM bit depth (with TPDF dithering for 16-bit PCM)
            for (ch in 0 until chCount) {
                var s = frameScratch[ch]
                if (!s.isFinite()) s = 0f
                when (enc) {
                    C.ENCODING_PCM_16BIT -> {
                        val dithered = if (dspNeeded) s + nextTpdfDither16() else s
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
