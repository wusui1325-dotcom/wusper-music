package com.wusper.music

import android.content.Context
import kotlin.math.abs

/**
 * Unified 32-bit Floating-Point Studio Audio & 10-Band EQ Controller.
 *
 * All audio processing (10-band RBJ Biquad EQ, Apple Music official curves, Sub-Bass Tightening,
 * Dynamic Range & Transient Punch, Mid-Side Spatial Soundstage, BS2B Acoustic Crossfeed, Air &
 * Analog Warmth, Late-Night Lift, and Soft-Clip Limiter) runs natively inside StudioAudioProcessor
 * in 32-bit float PCM. Android's legacy 5-band hardware AudioEffect classes are intentionally not
 * attached, eliminating AudioFlinger effect-insertion start-of-track pops and 5-band degradation.
 */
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
        val loudnessGainMb: Int = 0 // Used for Apple Music Late Night dynamic lift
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

    private var prefsLoaded: Boolean = false

    @Volatile
    private var studioProcessorRef: StudioAudioProcessor? = null

    var enabled: Boolean = true
        private set
    var presetIndex: Int = 0 // -1 = custom
        private set
    val gainsDb = FloatArray(BAND_COUNT) { 0f }
    var bassBoostStrength: Int = 0 // 0..1000 -> Sub-Bass Tightening
        private set
    var virtualizerStrength: Int = 250 // 0..1000 -> Mid-Side Spatial Soundstage (default 25%)
        private set
    var pitch: Float = 1.0f // 0.50f..2.00f
        private set
    var skipSilence: Boolean = false
        private set

    // 32-bit Floating-Point Studio Mastering DSP parameters (Golden Mastering Defaults)
    var bitPerfectDirect: Boolean = false
        private set
    var dynamicRangePercent: Int = 30 // 0..100 (default 30% transient & dynamic punch)
        private set
    var crossfeedPercent: Int = 0 // 0..100
        private set
    var airClarityPercent: Int = 25 // 0..100 (default 25% air & analog warmth)
        private set
    var softLimiterEnabled: Boolean = true
        private set

    fun bindStudioProcessor(processor: StudioAudioProcessor?) {
        studioProcessorRef = processor
        syncStudioProcessor()
    }

    private fun syncStudioProcessor() {
        val p = studioProcessorRef ?: return
        p.masterEnabled = enabled
        p.bitPerfectDirect = bitPerfectDirect
        p.dynamicRangeAmount = dynamicRangePercent / 100f
        p.stereoWidthAmount = virtualizerStrength / 1000f
        p.crossfeedAmount = crossfeedPercent / 100f
        p.airClarityAmount = airClarityPercent / 100f
        p.subBassAmount = bassBoostStrength / 1000f
        val lnMb = presets.getOrNull(presetIndex)?.loudnessGainMb ?: 0
        p.lateNightLift = if (lnMb > 0) (lnMb / 400f).coerceIn(0f, 1f) else 0f
        p.softLimiterEnabled = softLimiterEnabled
        p.updateEqGains(gainsDb)
        p.markCoeffsDirty()
    }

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
            for (i in 0 until BAND_COUNT) {
                val oldIdx = (i / 2).coerceIn(0, 4)
                gainsDb[i] = prefs.getFloat("eq_band_$oldIdx", 0f).coerceIn(-12f, 12f)
            }
        }
        bassBoostStrength = prefs.getInt("dsp_bass_boost", 0).coerceIn(0, 1000)
        pitch = prefs.getFloat("dsp_pitch", 1.0f).coerceIn(0.5f, 2.0f)
        skipSilence = prefs.getBoolean("dsp_skip_silence", false)

        val migratedV2 = prefs.getBoolean("studio_dsp_profile_v2", false)
        if (!migratedV2) {
            // Apply Golden Studio Mastering defaults on first v1.8.0 launch so fidelity lift is immediate
            bitPerfectDirect = false
            dynamicRangePercent = 30
            virtualizerStrength = prefs.getInt("dsp_virtualizer", 0).coerceAtLeast(250).coerceIn(0, 1000)
            crossfeedPercent = prefs.getInt("studio_crossfeed", 0).coerceIn(0, 100)
            airClarityPercent = 25
            softLimiterEnabled = true
            prefs.edit().putBoolean("studio_dsp_profile_v2", true).apply()
            savePrefs(context)
        } else {
            bitPerfectDirect = prefs.getBoolean("studio_bit_perfect", false)
            dynamicRangePercent = prefs.getInt("studio_dynamic_range", 30).coerceIn(0, 100)
            virtualizerStrength = prefs.getInt("dsp_virtualizer", 250).coerceIn(0, 1000)
            crossfeedPercent = prefs.getInt("studio_crossfeed", 0).coerceIn(0, 100)
            airClarityPercent = prefs.getInt("studio_air_clarity", 25).coerceIn(0, 100)
            softLimiterEnabled = prefs.getBoolean("studio_soft_limiter", true)
        }

        prefsLoaded = true
        syncStudioProcessor()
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
        editor.putBoolean("studio_bit_perfect", bitPerfectDirect)
        editor.putInt("studio_dynamic_range", dynamicRangePercent)
        editor.putInt("studio_crossfeed", crossfeedPercent)
        editor.putInt("studio_air_clarity", airClarityPercent)
        editor.putBoolean("studio_soft_limiter", softLimiterEnabled)
        editor.putBoolean("studio_dsp_profile_v2", true)
        editor.apply()
    }

    fun attachToSession(context: Context, audioSessionId: Int) {
        loadPrefs(context)
        // Intentionally do NOT attach Android legacy hardware AudioEffects (Equalizer / BassBoost /
        // Virtualizer / LoudnessEnhancer) to avoid AudioFlinger routing pops and 5-band degradation.
        syncStudioProcessor()
    }

    fun setEnabled(context: Context, on: Boolean) {
        enabled = on
        if (on) bitPerfectDirect = false
        savePrefs(context)
        syncStudioProcessor()
    }

    fun setBitPerfectDirect(context: Context, on: Boolean) {
        bitPerfectDirect = on
        savePrefs(context)
        syncStudioProcessor()
    }

    fun setDynamicRange(context: Context, percent: Int) {
        dynamicRangePercent = percent.coerceIn(0, 100)
        if (dynamicRangePercent > 0) {
            bitPerfectDirect = false
            enabled = true
        }
        savePrefs(context)
        syncStudioProcessor()
    }

    fun setCrossfeed(context: Context, percent: Int) {
        crossfeedPercent = percent.coerceIn(0, 100)
        if (crossfeedPercent > 0) {
            bitPerfectDirect = false
            enabled = true
        }
        savePrefs(context)
        syncStudioProcessor()
    }

    fun setAirClarity(context: Context, percent: Int) {
        airClarityPercent = percent.coerceIn(0, 100)
        if (airClarityPercent > 0) {
            bitPerfectDirect = false
            enabled = true
        }
        savePrefs(context)
        syncStudioProcessor()
    }

    fun setSoftLimiter(context: Context, on: Boolean) {
        softLimiterEnabled = on
        savePrefs(context)
        syncStudioProcessor()
    }

    fun applyPreset(context: Context, index: Int) {
        val p = presets.getOrNull(index) ?: return
        presetIndex = index
        enabled = true
        bitPerfectDirect = false
        for (i in 0 until BAND_COUNT) gainsDb[i] = p.gainsDb[i]
        savePrefs(context)
        syncStudioProcessor()
    }

    fun setBandGainDb(context: Context, bandIdx: Int, gainDb: Float) {
        if (bandIdx !in 0 until BAND_COUNT) return
        gainsDb[bandIdx] = gainDb.coerceIn(-12f, 12f)
        presetIndex = -1
        enabled = true
        bitPerfectDirect = false
        savePrefs(context)
        syncStudioProcessor()
    }

    fun setBassBoost(context: Context, strength: Int) {
        bassBoostStrength = strength.coerceIn(0, 1000)
        if (bassBoostStrength > 0) {
            enabled = true
            bitPerfectDirect = false
        }
        savePrefs(context)
        syncStudioProcessor()
    }

    fun setVirtualizer(context: Context, strength: Int) {
        virtualizerStrength = strength.coerceIn(0, 1000)
        if (virtualizerStrength > 0) {
            enabled = true
            bitPerfectDirect = false
        }
        savePrefs(context)
        syncStudioProcessor()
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
        bitPerfectDirect = false
        for (i in 0 until BAND_COUNT) gainsDb[i] = 0f
        bassBoostStrength = 0
        virtualizerStrength = 0
        pitch = 1.0f
        skipSilence = false
        dynamicRangePercent = 0
        crossfeedPercent = 0
        airClarityPercent = 0
        softLimiterEnabled = true
        savePrefs(context)
        syncStudioProcessor()
    }

    fun currentLabel(): String {
        if (bitPerfectDirect) return "位元直通"
        if (!enabled) return "EQ 關閉"
        val p = presets.getOrNull(presetIndex)
        val hasStudio = dynamicRangePercent > 0 || crossfeedPercent > 0 || airClarityPercent > 0 || virtualizerStrength > 0
        return if (p != null) {
            when {
                p.id == "flat" && hasStudio -> "母帶增強"
                p.id == "flat" -> "EQ 原音"
                else -> p.name
            }
        } else {
            "EQ 自訂"
        }
    }

    fun isModified(): Boolean {
        if (bitPerfectDirect) return true
        val presetLoudness = presets.getOrNull(presetIndex)?.loudnessGainMb ?: 0
        val hasStudio = enabled && (dynamicRangePercent > 0 || crossfeedPercent > 0 || airClarityPercent > 0)
        return hasStudio ||
            (enabled && (gainsDb.any { abs(it) > 0.1f } || bassBoostStrength > 0 || virtualizerStrength > 0 || presetLoudness > 0)) ||
            abs(pitch - 1.0f) > 0.01f || skipSilence
    }

    fun release() {
        // Nothing to release in system AudioFlinger; StudioAudioProcessor lifecycle is owned by PlaybackService.
    }
}
