package com.wusper.music

import android.content.Context
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer

object AudioEqEngine {

    data class Preset(val name: String, val gainsDb: FloatArray)

    val presets = listOf(
        Preset("原音", floatArrayOf(0f, 0f, 0f, 0f, 0f)),
        Preset("重低音", floatArrayOf(6f, 4f, 0f, 1f, 2f)),
        Preset("人聲", floatArrayOf(-2f, 1f, 5f, 3f, 1f)),
        Preset("清澈", floatArrayOf(1f, 0f, 2f, 4f, 6f)),
        Preset("空間", floatArrayOf(4f, 2f, -1f, 3f, 5f)),
        Preset("搖滾", floatArrayOf(5f, 2f, -1f, 3f, 5f)),
        Preset("爵士", floatArrayOf(3f, 1f, 2f, 3f, 4f)),
        Preset("夜間", floatArrayOf(-3f, 0f, 2f, 1f, -2f))
    )

    val bandLabels = arrayOf("60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz")

    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    @Suppress("DEPRECATION")
    private var virtualizer: Virtualizer? = null
    private var attachedSessionId: Int = 0

    var enabled: Boolean = true
        private set
    var presetIndex: Int = 0 // -1 = custom
        private set
    val gainsDb = FloatArray(5) { 0f }
    var bassBoostStrength: Int = 0 // 0..1000
        private set
    var virtualizerStrength: Int = 0 // 0..1000
        private set
    var pitch: Float = 1.0f // 0.50f..2.00f
        private set
    var skipSilence: Boolean = false
        private set

    fun loadPrefs(context: Context) {
        val prefs = context.getSharedPreferences("wusper_music_prefs", Context.MODE_PRIVATE)
        enabled = prefs.getBoolean("eq_enabled", true)
        presetIndex = prefs.getInt("eq_preset", 0)
        for (i in 0 until 5) {
            gainsDb[i] = prefs.getFloat("eq_band_$i", 0f)
        }
        bassBoostStrength = prefs.getInt("dsp_bass_boost", 0).coerceIn(0, 1000)
        virtualizerStrength = prefs.getInt("dsp_virtualizer", 0).coerceIn(0, 1000)
        pitch = prefs.getFloat("dsp_pitch", 1.0f).coerceIn(0.5f, 2.0f)
        skipSilence = prefs.getBoolean("dsp_skip_silence", false)
    }

    private fun savePrefs(context: Context) {
        val editor = context.getSharedPreferences("wusper_music_prefs", Context.MODE_PRIVATE).edit()
        editor.putBoolean("eq_enabled", enabled)
        editor.putInt("eq_preset", presetIndex)
        for (i in 0 until 5) {
            editor.putFloat("eq_band_$i", gainsDb[i])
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
            equalizer = Equalizer(0, audioSessionId).also { it.enabled = enabled }
        } catch (_: Exception) {
            equalizer = null
        }
        try {
            bassBoost = BassBoost(0, audioSessionId).also { it.enabled = enabled && bassBoostStrength > 0 }
        } catch (_: Exception) {
            bassBoost = null
        }
        try {
            virtualizer = Virtualizer(0, audioSessionId).also { it.enabled = enabled && virtualizerStrength > 0 }
        } catch (_: Exception) {
            virtualizer = null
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
        for (i in 0 until 5) gainsDb[i] = p.gainsDb[i]
        savePrefs(context)
        applyToHardware()
    }

    fun setBandGainDb(context: Context, bandIdx: Int, gainDb: Float) {
        if (bandIdx !in 0 until 5) return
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
        for (i in 0 until 5) gainsDb[i] = 0f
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
        return if (p != null) "EQ ${p.name}" else "EQ 自訂"
    }

    fun isModified(): Boolean =
        (enabled && (gainsDb.any { kotlin.math.abs(it) > 0.1f } || bassBoostStrength > 0 || virtualizerStrength > 0)) ||
            kotlin.math.abs(pitch - 1.0f) > 0.01f || skipSilence

    @Suppress("DEPRECATION")
    private fun applyToHardware() {
        equalizer?.let { eq ->
            try {
                eq.enabled = enabled
                val numBands = eq.numberOfBands.toInt().coerceAtLeast(0)
                if (numBands > 0) {
                    val range = eq.bandLevelRange
                    val minMb = range[0].toInt()
                    val maxMb = range[1].toInt()
                    for (b in 0 until numBands) {
                        val srcIdx = ((b.toFloat() / numBands.toFloat()) * 5f).toInt().coerceIn(0, 4)
                        val targetMb = (gainsDb[srcIdx] * 100f).toInt().coerceIn(minMb, maxMb)
                        eq.setBandLevel(b.toShort(), targetMb.toShort())
                    }
                }
            } catch (_: Exception) {}
        }
        bassBoost?.let { bb ->
            try {
                bb.enabled = enabled && bassBoostStrength > 0
                if (bb.strengthSupported) {
                    bb.setStrength(bassBoostStrength.toShort())
                }
            } catch (_: Exception) {}
        }
        virtualizer?.let { virt ->
            try {
                virt.enabled = enabled && virtualizerStrength > 0
                if (virt.strengthSupported) {
                    virt.setStrength(virtualizerStrength.toShort())
                }
            } catch (_: Exception) {}
        }
    }

    fun release() {
        try { equalizer?.release() } catch (_: Exception) {}
        try { bassBoost?.release() } catch (_: Exception) {}
        try { virtualizer?.release() } catch (_: Exception) {}
        equalizer = null
        bassBoost = null
        virtualizer = null
        attachedSessionId = 0
    }
}
