package com.wusper.music

import android.content.Context
import android.media.audiofx.Equalizer

object AudioEqEngine {

    data class Preset(val name: String, val gainsDb: FloatArray)

    val presets = listOf(
        Preset("原音", floatArrayOf(0f, 0f, 0f, 0f, 0f)),
        Preset("重低音", floatArrayOf(6f, 4f, 0f, 1f, 2f)),
        Preset("人聲", floatArrayOf(-2f, 1f, 5f, 3f, 1f)),
        Preset("清澈", floatArrayOf(1f, 0f, 2f, 4f, 6f)),
        Preset("空間", floatArrayOf(4f, 2f, -1f, 3f, 5f))
    )

    val bandLabels = arrayOf("60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz")

    private var equalizer: Equalizer? = null
    private var attachedSessionId: Int = 0

    var enabled: Boolean = true
        private set
    var presetIndex: Int = 0 // -1 = custom
        private set
    val gainsDb = FloatArray(5) { 0f }

    fun loadPrefs(context: Context) {
        val prefs = context.getSharedPreferences("wusper_music_prefs", Context.MODE_PRIVATE)
        enabled = prefs.getBoolean("eq_enabled", true)
        presetIndex = prefs.getInt("eq_preset", 0)
        for (i in 0 until 5) {
            gainsDb[i] = prefs.getFloat("eq_band_$i", 0f)
        }
    }

    private fun savePrefs(context: Context) {
        val editor = context.getSharedPreferences("wusper_music_prefs", Context.MODE_PRIVATE).edit()
        editor.putBoolean("eq_enabled", enabled)
        editor.putInt("eq_preset", presetIndex)
        for (i in 0 until 5) {
            editor.putFloat("eq_band_$i", gainsDb[i])
        }
        editor.apply()
    }

    fun attachToSession(context: Context, audioSessionId: Int) {
        if (audioSessionId <= 0) return
        loadPrefs(context)
        if (attachedSessionId == audioSessionId && equalizer != null) {
            applyToHardware()
            return
        }
        release()
        try {
            equalizer = Equalizer(0, audioSessionId).also {
                attachedSessionId = audioSessionId
                it.enabled = enabled
            }
            applyToHardware()
        } catch (_: Exception) {
            equalizer = null
            attachedSessionId = 0
        }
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

    fun currentLabel(): String {
        if (!enabled) return "EQ 關閉"
        val p = presets.getOrNull(presetIndex)
        return if (p != null) "EQ ${p.name}" else "EQ 自訂"
    }

    fun isModified(): Boolean = enabled && gainsDb.any { kotlin.math.abs(it) > 0.1f }

    private fun applyToHardware() {
        val eq = equalizer ?: return
        try {
            eq.enabled = enabled
            val numBands = eq.numberOfBands.toInt().coerceAtLeast(0)
            if (numBands == 0) return
            val range = eq.bandLevelRange
            val minMb = range[0].toInt()
            val maxMb = range[1].toInt()
            for (b in 0 until numBands) {
                val srcIdx = ((b.toFloat() / numBands.toFloat()) * 5f).toInt().coerceIn(0, 4)
                val targetMb = (gainsDb[srcIdx] * 100f).toInt().coerceIn(minMb, maxMb)
                eq.setBandLevel(b.toShort(), targetMb.toShort())
            }
        } catch (_: Exception) {}
    }

    fun release() {
        try { equalizer?.release() } catch (_: Exception) {}
        equalizer = null
        attachedSessionId = 0
    }
}
