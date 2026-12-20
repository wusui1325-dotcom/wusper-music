package com.wusper.music

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import kotlin.math.abs
import kotlin.math.ln

object AudioEqEngine {

    const val BAND_COUNT = 10

    val bandFreqsHz = floatArrayOf(
        32f, 64f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f
    )

    val bandLabels = arrayOf(
        "32 Hz", "64 Hz", "125 Hz", "250 Hz", "500 Hz",
        "1 kHz", "2 kHz", "4 kHz", "8 kHz", "16 kHz"
    )

    data class Preset(
        val id: String,
        val name: String,
        val category: String, // "wusper" | "apple"
        val gainsDb: FloatArray,
        val loudnessGainMb: Int = 0 // Used for Apple Music Late Night dynamic loudness lift
    )

    val presets = listOf(
        // --- Wusper 精選調音 ---
        Preset("flat", "原音 (Flat)", "wusper", floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)),
        Preset("w_bass", "重低音", "wusper", floatArrayOf(5.5f, 6.0f, 4.5f, 2.5f, 0.5f, 0f, 0.5f, 1.0f, 1.5f, 2.0f)),
        Preset("w_vocal", "人聲", "wusper", floatArrayOf(-2.0f, -1.5f, -0.5f, 1.0f, 3.5f, 5.0f, 4.0f, 2.5f, 1.0f, 0.5f)),
        Preset("w_crisp", "清澈", "wusper", floatArrayOf(0.5f, 1.0f, 0.5f, 0f, 0.5f, 2.0f, 3.0f, 4.0f, 5.0f, 6.0f)),
        Preset("w_spatial", "空間劇院", "wusper", floatArrayOf(4.0f, 3.5f, 2.0f, 0.5f, -1.0f, -0.5f, 1.5f, 3.0f, 4.5f, 5.0f)),

        // --- Apple Music 官方 10 段調音 (32Hz – 16kHz) ---
        Preset("apple_acoustic", "Apple 原聲", "apple", floatArrayOf(5.0f, 4.9f, 4.0f, 1.1f, 2.2f, 1.8f, 3.5f, 4.1f, 3.6f, 2.2f)),
        Preset("apple_bass_booster", "Apple 增強低音", "apple", floatArrayOf(5.5f, 4.3f, 3.5f, 2.5f, 1.3f, 0f, 0f, 0f, 0f, 0f)),
        Preset("apple_bass_reducer", "Apple 減少低音", "apple", floatArrayOf(-5.5f, -4.3f, -3.5f, -2.5f, -1.3f, 0f, 0f, 0f, 0f, 0f)),
        Preset("apple_classical", "Apple 古典", "apple", floatArrayOf(4.8f, 3.8f, 3.0f, 2.5f, -1.5f, -1.5f, 0f, 2.3f, 3.3f, 3.8f)),
        Preset("apple_dance", "Apple 舞曲", "apple", floatArrayOf(3.6f, 6.6f, 5.0f, 0f, 1.9f, 3.7f, 5.2f, 4.5f, 3.6f, 0f)),
        Preset("apple_deep", "Apple 深沉", "apple", floatArrayOf(5.0f, 3.6f, 1.8f, 1.0f, 2.9f, 2.5f, 1.5f, -2.2f, -3.6f, -4.6f)),
        Preset("apple_electronic", "Apple 電子", "apple", floatArrayOf(4.3f, 3.8f, 1.2f, 0f, -2.2f, 2.3f, 0.9f, 1.3f, 4.0f, 4.8f)),
        Preset("apple_hiphop", "Apple 嘻哈", "apple", floatArrayOf(5.0f, 4.3f, 1.5f, 3.0f, -1.0f, -1.0f, 1.5f, -0.5f, 2.0f, 3.0f)),
        Preset("apple_jazz", "Apple 爵士", "apple", floatArrayOf(4.0f, 3.0f, 1.5f, 2.3f, -1.5f, -1.5f, 0f, 1.5f, 3.0f, 3.8f)),
        Preset("apple_latin", "Apple 拉丁", "apple", floatArrayOf(4.5f, 3.0f, 0f, 0f, -1.5f, -1.5f, -1.5f, 0f, 3.0f, 4.5f)),
        Preset("apple_late_night", "Apple 深夜", "apple", floatArrayOf(1.5f, 1.0f, 0.5f, 1.0f, 2.0f, 2.5f, 2.0f, 1.0f, 0f, -1.0f), loudnessGainMb = 320),
        Preset("apple_loudness", "Apple 響度", "apple", floatArrayOf(6.0f, 4.0f, 0f, 0f, -2.0f, 0f, -1.0f, -5.0f, 5.0f, 1.0f)),
        Preset("apple_lounge", "Apple 沙發音樂", "apple", floatArrayOf(-3.0f, -1.5f, -0.5f, 1.5f, 4.0f, 2.5f, 0f, -1.5f, 2.0f, 1.0f)),
        Preset("apple_piano", "Apple 鋼琴", "apple", floatArrayOf(3.0f, 2.0f, 0f, 2.5f, 3.0f, 1.5f, 3.5f, 4.5f, 3.0f, 3.5f)),
        Preset("apple_pop", "Apple 流行", "apple", floatArrayOf(-1.5f, -1.0f, 0f, 2.0f, 4.0f, 4.0f, 2.0f, 0f, -1.0f, -1.5f)),
        Preset("apple_rnb", "Apple R&B", "apple", floatArrayOf(2.6f, 6.9f, 5.7f, 1.3f, -2.2f, -1.5f, 2.3f, 2.7f, 3.0f, 3.8f)),
        Preset("apple_rock", "Apple 搖滾", "apple", floatArrayOf(5.0f, 4.0f, 3.0f, 1.5f, -0.5f, -1.0f, 0.5f, 2.5f, 3.5f, 4.5f)),
        Preset("apple_small_speakers", "Apple 小型揚聲器", "apple", floatArrayOf(5.5f, 4.3f, 3.5f, 2.5f, 1.3f, 0f, -1.3f, -2.5f, -3.5f, -4.3f)),
        Preset("apple_spoken_word", "Apple 人聲朗讀", "apple", floatArrayOf(-3.5f, -0.5f, 0f, 0.7f, 3.5f, 4.6f, 4.8f, 4.3f, 2.5f, 0f)),
        Preset("apple_treble_booster", "Apple 增強高音", "apple", floatArrayOf(0f, 0f, 0f, 0f, 0f, 1.3f, 2.5f, 3.5f, 4.3f, 5.5f)),
        Preset("apple_treble_reducer", "Apple 減少高音", "apple", floatArrayOf(0f, 0f, 0f, 0f, 0f, -1.3f, -2.5f, -3.5f, -4.3f, -5.5f)),
        Preset("apple_vocal_booster", "Apple 增強人聲", "apple", floatArrayOf(-1.5f, -3.0f, -3.0f, 1.5f, 3.8f, 3.8f, 3.0f, 1.5f, 0f, -1.5f))
    )

    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    @Suppress("DEPRECATION")
    private var virtualizer: Virtualizer? = null
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var attachedSessionId: Int = 0
    private var prefsLoaded: Boolean = false

    var enabled: Boolean = true
        private set
    var presetIndex: Int = 0 // -1 = custom
        private set
    val gainsDb = FloatArray(BAND_COUNT) { 0f }
    var bassBoostStrength: Int = 0 // 0..1000
        private set
    var virtualizerStrength: Int = 0 // 0..1000
        private set
    var pitch: Float = 1.0f // 0.50f..2.00f
        private set
    var skipSilence: Boolean = false
        private set

    fun loadPrefs(context: Context, force: Boolean = false) {
        if (prefsLoaded && !force) return
        val prefs = context.getSharedPreferences("wusper_music_prefs", Context.MODE_PRIVATE)
        enabled = prefs.getBoolean("eq_enabled", true)
        val savedId = prefs.getString("eq_preset_id", null)
        presetIndex = if (savedId != null) {
            if (savedId == "custom") -1 else presets.indexOfFirst { it.id == savedId }.takeIf { it >= 0 } ?: 0
        } else {
            val legacyIdx = prefs.getInt("eq_preset", 0)
            if (legacyIdx in presets.indices) legacyIdx else 0
        }

        val has10Band = prefs.contains("eq10_band_0")
        if (has10Band) {
            for (i in 0 until BAND_COUNT) {
                gainsDb[i] = prefs.getFloat("eq10_band_$i", 0f).coerceIn(-12f, 12f)
            }
        } else if (presetIndex in presets.indices) {
            for (i in 0 until BAND_COUNT) gainsDb[i] = presets[presetIndex].gainsDb[i]
        } else {
            // Migrate legacy 5-band custom gains to 10-band
            for (i in 0 until BAND_COUNT) {
                val oldIdx = (i / 2).coerceIn(0, 4)
                gainsDb[i] = prefs.getFloat("eq_band_$oldIdx", 0f).coerceIn(-12f, 12f)
            }
        }
        bassBoostStrength = prefs.getInt("dsp_bass_boost", 0).coerceIn(0, 1000)
        virtualizerStrength = prefs.getInt("dsp_virtualizer", 0).coerceIn(0, 1000)
        pitch = prefs.getFloat("dsp_pitch", 1.0f).coerceIn(0.5f, 2.0f)
        skipSilence = prefs.getBoolean("dsp_skip_silence", false)
        prefsLoaded = true
    }

    private fun savePrefs(context: Context) {
        val editor = context.getSharedPreferences("wusper_music_prefs", Context.MODE_PRIVATE).edit()
        editor.putBoolean("eq_enabled", enabled)
        editor.putInt("eq_preset", presetIndex)
        editor.putString("eq_preset_id", presets.getOrNull(presetIndex)?.id ?: "custom")
        for (i in 0 until BAND_COUNT) {
            editor.putFloat("eq10_band_$i", gainsDb[i])
        }
        editor.putInt("dsp_bass_boost", bassBoostStrength)
        editor.putInt("dsp_virtualizer", virtualizerStrength)
        editor.putFloat("dsp_pitch", pitch)
        editor.putBoolean("dsp_skip_silence", skipSilence)
        editor.apply()
    }

    @Suppress("DEPRECATION")
    fun attachToSession(context: Context, audioSessionId: Int) {
        if (audioSessionId <= 0) return
        loadPrefs(context)
        if (attachedSessionId == audioSessionId && equalizer != null) {
            applyToHardware()
            return
        }
        release()
        attachedSessionId = audioSessionId
        try {
            equalizer = Equalizer(0, audioSessionId)
        } catch (_: Exception) {
            equalizer = null
        }
        try {
            bassBoost = BassBoost(0, audioSessionId)
        } catch (_: Exception) {
            bassBoost = null
        }
        try {
            virtualizer = Virtualizer(0, audioSessionId)
        } catch (_: Exception) {
            virtualizer = null
        }
        try {
            loudnessEnhancer = LoudnessEnhancer(audioSessionId)
        } catch (_: Exception) {
            loudnessEnhancer = null
        }
        applyToHardware()
    }

    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        savePrefs(context)
        applyToHardware()
    }

    fun applyPreset(context: Context, index: Int) {
        val p = presets.getOrNull(index) ?: return
        presetIndex = index
        enabled = true
        for (i in 0 until BAND_COUNT) gainsDb[i] = p.gainsDb[i]
        savePrefs(context)
        applyToHardware()
    }

    fun setBandGainDb(context: Context, bandIdx: Int, gainDb: Float) {
        if (bandIdx !in 0 until BAND_COUNT) return
        gainsDb[bandIdx] = gainDb.coerceIn(-12f, 12f)
        presetIndex = -1
        enabled = true
        savePrefs(context)
        applyToHardware()
    }

    fun setBassBoost(context: Context, strength: Int) {
        bassBoostStrength = strength.coerceIn(0, 1000)
        enabled = true
        savePrefs(context)
        applyToHardware()
    }

    fun setVirtualizer(context: Context, strength: Int) {
        virtualizerStrength = strength.coerceIn(0, 1000)
        enabled = true
        savePrefs(context)
        applyToHardware()
    }

    fun setPitch(context: Context, value: Float) {
        pitch = value.coerceIn(0.5f, 2.0f)
        savePrefs(context)
    }

    fun setSkipSilence(context: Context, on: Boolean) {
        skipSilence = on
        savePrefs(context)
    }

    fun resetAll(context: Context) {
        presetIndex = 0
        enabled = true
        for (i in 0 until BAND_COUNT) gainsDb[i] = 0f
        bassBoostStrength = 0
        virtualizerStrength = 0
        pitch = 1.0f
        skipSilence = false
        savePrefs(context)
        applyToHardware()
    }

    fun currentLabel(): String {
        if (!enabled) return "EQ 關閉"
        val p = presets.getOrNull(presetIndex)
        return if (p != null) {
            if (p.id == "flat") "EQ 原音" else p.name
        } else {
            "EQ 自訂"
        }
    }

    fun isModified(): Boolean {
        val presetLoudness = presets.getOrNull(presetIndex)?.loudnessGainMb ?: 0
        return (enabled && (gainsDb.any { abs(it) > 0.1f } || bassBoostStrength > 0 || virtualizerStrength > 0 || presetLoudness > 0)) ||
            abs(pitch - 1.0f) > 0.01f || skipSilence
    }

    /**
     * Log-frequency interpolation from our 10-band octave curve (32Hz..16kHz)
     * to any Android hardware equalizer band's actual center frequency.
     */
    private fun interpolateGainAtHz(freqHz: Float): Float {
        if (freqHz <= bandFreqsHz.first()) return gainsDb.first()
        if (freqHz >= bandFreqsHz.last()) return gainsDb.last()
        val logF = ln(freqHz.toDouble())
        for (i in 0 until BAND_COUNT - 1) {
            val f0 = bandFreqsHz[i]
            val f1 = bandFreqsHz[i + 1]
            if (freqHz in f0..f1) {
                val l0 = ln(f0.toDouble())
                val l1 = ln(f1.toDouble())
                val t = ((logF - l0) / (l1 - l0)).toFloat().coerceIn(0f, 1f)
                return gainsDb[i] * (1f - t) + gainsDb[i + 1] * t
            }
        }
        return 0f
    }

    @Suppress("DEPRECATION")
    private fun applyToHardware() {
        val hasEqCurve = enabled && gainsDb.any { abs(it) > 0.05f }
        equalizer?.let { eq ->
            try {
                // Power optimization: disable hardware Equalizer DSP when curve is completely flat or off
                eq.enabled = hasEqCurve
                if (hasEqCurve) {
                    val numBands = eq.numberOfBands.toInt().coerceAtLeast(0)
                    if (numBands > 0) {
                        val range = eq.bandLevelRange
                        val minMb = range[0].toInt()
                        val maxMb = range[1].toInt()
                        for (b in 0 until numBands) {
                            val centerHz = (eq.getCenterFreq(b.toShort()) / 1000f).coerceAtLeast(20f)
                            val interpDb = interpolateGainAtHz(centerHz)
                            val targetMb = (interpDb * 100f).toInt().coerceIn(minMb, maxMb)
                            eq.setBandLevel(b.toShort(), targetMb.toShort())
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        val bbActive = enabled && bassBoostStrength > 0
        bassBoost?.let { bb ->
            try {
                bb.enabled = bbActive
                if (bbActive && bb.strengthSupported) {
                    bb.setStrength(bassBoostStrength.toShort())
                }
            } catch (_: Exception) {}
        }

        val virtActive = enabled && virtualizerStrength > 0
        virtualizer?.let { virt ->
            try {
                virt.enabled = virtActive
                if (virtActive && virt.strengthSupported) {
                    virt.setStrength(virtualizerStrength.toShort())
                }
            } catch (_: Exception) {}
        }

        val targetLoudnessMb = if (enabled) (presets.getOrNull(presetIndex)?.loudnessGainMb ?: 0) else 0
        loudnessEnhancer?.let { le ->
            try {
                le.enabled = targetLoudnessMb > 0
                if (targetLoudnessMb > 0) {
                    le.setTargetGain(targetLoudnessMb)
                }
            } catch (_: Exception) {}
        }
    }

    fun release() {
        try { equalizer?.release() } catch (_: Exception) {}
        try { bassBoost?.release() } catch (_: Exception) {}
        try { virtualizer?.release() } catch (_: Exception) {}
        try { loudnessEnhancer?.release() } catch (_: Exception) {}
        equalizer = null
        bassBoost = null
        virtualizer = null
        loudnessEnhancer = null
        attachedSessionId = 0
    }
}
