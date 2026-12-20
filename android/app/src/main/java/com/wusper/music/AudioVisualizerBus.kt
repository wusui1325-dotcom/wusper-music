package com.wusper.music

import android.content.Context
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

data class VisualizerParams(
    // 音訊響應參數
    var sensitivity: Float = 1.30f,      // 靈敏度 / 增益 1.30x
    var smoothing: Float = 0.82f,        // 平滑阻尼 0.82
    var fftSize: Int = 4096,             // FFT 解析度 4096 (256/512/1024/2048/4096)
    // 三頻段視覺權重
    var bassWeight: Float = 1.10f,       // 低頻 Bass 1.10x
    var midWeight: Float = 1.00f,        // 中頻 Mid 1.00x
    var trebleWeight: Float = 1.10f,     // 高頻 Treble 1.10x
    // 幾何與動態物理
    var density: Int = 128,              // 元素密度 128
    var scale: Float = 1.10f,            // 整體縮放 1.10x
    var rotationSpeed: Float = 0.05f,    // 旋轉速度 0.05
    var lineWidth: Float = 2.5f,         // 線條粗細 2.5 px
    var beatPulseScale: Float = 1.20f,   // 節拍脈衝縮放 1.20
    // 光效與軌跡氛圍
    var trail: Float = 0.92f,            // 殘影軌跡 (Trail) 0.92
    var glow: Float = 0f,                // 發光輝度 (Glow) 0 px (純現代建築風格預設關閉)
    var beatShake: Float = 1.00f,        // 節拍鏡頭微震 1.00
    var showGrid: Boolean = false,       // 建築參考格線 OFF
    var showPeakCaps: Boolean = true,    // 峰值殘留頂帽 ON
    var showHud: Boolean = true,         // 畫面角落 HUD 資訊 ON
    var visualStyle: Int = 0             // 0=波紋 Radial, 1=頻譜 Horizon, 2=軌道 Orbital
)

object AudioVisualizerBus {
    private const val RING_SIZE = 32768 // Power of 2; ~680ms at 48kHz contiguous PCM
    private val ringBuffer = FloatArray(RING_SIZE)
    private val activeConsumers = AtomicInteger(0)

    @Volatile
    private var writePos = 0

    @Volatile
    private var filledCount = 0

    @Volatile
    var lastSampleTimeMs: Long = 0L
        private set

    @Volatile
    var isPlaybackActive: Boolean = false
        private set

    @Volatile
    var liveRms: Float = 0f
        private set

    @Volatile
    var livePeak: Float = 0f
        private set

    @Volatile
    var liveRmsDb: Float = -96f
        private set

    @Volatile
    var livePeakDb: Float = -96f
        private set

    @Volatile
    var livePcmSampleRate: Int = 48000
        private set

    @Volatile
    var livePcmChannels: Int = 2
        private set

    @Volatile
    var livePcmBitDepth: Int = 16
        private set

    @Volatile
    var livePcmEncodingName: String = ""
        private set

    @Volatile
    var totalPacketsTapped: Long = 0L
        private set

    val params = VisualizerParams()

    /**
     * True only when at least one foreground visual consumer (Visualizer or Live Meter)
     * is currently visible and animating. When false (background playback, screen off,
     * or cover-art mode), the audio sink skips all PCM decoding and FFT buffer writes.
     */
    val hasActiveConsumer: Boolean
        get() = activeConsumers.get() > 0

    fun registerConsumer() {
        activeConsumers.incrementAndGet()
    }

    fun unregisterConsumer() {
        val next = activeConsumers.decrementAndGet()
        if (next < 0) {
            activeConsumers.set(0)
        }
        if (activeConsumers.get() == 0) {
            liveRms = 0f
            livePeak = 0f
            liveRmsDb = -96f
            livePeakDb = -96f
        }
    }

    fun updateFormatMetadata(
        sampleRate: Int,
        channels: Int,
        bitDepth: Int,
        encodingName: String = ""
    ) {
        if (sampleRate > 0) livePcmSampleRate = sampleRate
        if (channels > 0) livePcmChannels = channels
        if (bitDepth > 0) livePcmBitDepth = bitDepth
        if (encodingName.isNotBlank()) livePcmEncodingName = encodingName
    }

    fun setPlaybackActive(active: Boolean) {
        isPlaybackActive = active
        if (!active) {
            liveRms = 0f
            livePeak = 0f
            liveRmsDb = -96f
            livePeakDb = -96f
        }
    }

    fun clear() {
        ringBuffer.fill(0f)
        writePos = 0
        filledCount = 0
        liveRms = 0f
        livePeak = 0f
        liveRmsDb = -96f
        livePeakDb = -96f
    }

    fun pushMonoSamples(
        samples: FloatArray,
        count: Int,
        sampleRate: Int,
        channels: Int,
        bitDepth: Int,
        encodingName: String = ""
    ) {
        if (count <= 0 || !hasActiveConsumer) return
        livePcmSampleRate = if (sampleRate > 0) sampleRate else 48000
        livePcmChannels = if (channels > 0) channels else 2
        livePcmBitDepth = if (bitDepth > 0) bitDepth else 16
        if (encodingName.isNotBlank()) livePcmEncodingName = encodingName

        var sumSq = 0.0
        var peak = 0f
        var wp = writePos
        for (i in 0 until count) {
            val s = samples[i].coerceIn(-1f, 1f)
            ringBuffer[wp] = s
            wp = (wp + 1) and (RING_SIZE - 1)
            sumSq += (s * s).toDouble()
            val a = abs(s)
            if (a > peak) peak = a
        }
        writePos = wp
        filledCount = (filledCount + count).coerceAtMost(RING_SIZE)
        val rms = sqrt(sumSq / count).toFloat()
        liveRms = rms
        livePeak = peak
        liveRmsDb = if (rms > 1e-5f) (20.0 * log10(rms.toDouble())).toFloat().coerceIn(-96f, 0f) else -96f
        livePeakDb = if (peak > 1e-5f) (20.0 * log10(peak.toDouble())).toFloat().coerceIn(-96f, 0f) else -96f
        lastSampleTimeMs = System.currentTimeMillis()
        totalPacketsTapped++
    }

    fun copyLatestSamples(dest: FloatArray, count: Int): Boolean {
        val n = count.coerceAtMost(RING_SIZE).coerceAtMost(dest.size)
        val fresh = filledCount >= 128 &&
            (System.currentTimeMillis() - lastSampleTimeMs) < 2500L
        if (!fresh) {
            dest.fill(0f, 0, n)
            return false
        }
        var idx = (writePos - n) and (RING_SIZE - 1)
        for (i in 0 until n) {
            dest[i] = ringBuffer[idx]
            idx = (idx + 1) and (RING_SIZE - 1)
        }
        return true
    }

    fun livePcmBitrateKbps(): Int {
        if (livePcmSampleRate <= 0) return 0
        return (livePcmSampleRate.toLong() * livePcmChannels * livePcmBitDepth / 1000L).toInt()
    }

    fun loadParams(context: Context) {
        val p = context.getSharedPreferences("wusper_viz_prefs", Context.MODE_PRIVATE)
        params.sensitivity = p.getFloat("sensitivity", 1.30f)
        params.smoothing = p.getFloat("smoothing", 0.82f)
        params.fftSize = p.getInt("fftSize", 4096)
        params.bassWeight = p.getFloat("bassWeight", 1.10f)
        params.midWeight = p.getFloat("midWeight", 1.00f)
        params.trebleWeight = p.getFloat("trebleWeight", 1.10f)
        params.density = p.getInt("density", 128)
        params.scale = p.getFloat("scale", 1.10f)
        params.rotationSpeed = p.getFloat("rotationSpeed", 0.05f)
        params.lineWidth = p.getFloat("lineWidth", 2.5f)
        params.beatPulseScale = p.getFloat("beatPulseScale", 1.20f)
        params.trail = p.getFloat("trail", 0.92f)
        params.glow = p.getFloat("glow", 0f)
        params.beatShake = p.getFloat("beatShake", 1.00f)
        params.showGrid = p.getBoolean("showGrid", false)
        params.showPeakCaps = p.getBoolean("showPeakCaps", true)
        params.showHud = p.getBoolean("showHud", true)
        params.visualStyle = p.getInt("visualStyle", 0).coerceIn(0, 3)
    }

    fun saveParams(context: Context) {
        context.getSharedPreferences("wusper_viz_prefs", Context.MODE_PRIVATE).edit()
            .putFloat("sensitivity", params.sensitivity)
            .putFloat("smoothing", params.smoothing)
            .putInt("fftSize", params.fftSize)
            .putFloat("bassWeight", params.bassWeight)
            .putFloat("midWeight", params.midWeight)
            .putFloat("trebleWeight", params.trebleWeight)
            .putInt("density", params.density)
            .putFloat("scale", params.scale)
            .putFloat("rotationSpeed", params.rotationSpeed)
            .putFloat("lineWidth", params.lineWidth)
            .putFloat("beatPulseScale", params.beatPulseScale)
            .putFloat("trail", params.trail)
            .putFloat("glow", params.glow)
            .putFloat("beatShake", params.beatShake)
            .putBoolean("showGrid", params.showGrid)
            .putBoolean("showPeakCaps", params.showPeakCaps)
            .putBoolean("showHud", params.showHud)
            .putInt("visualStyle", params.visualStyle)
            .apply()
    }

    fun resetDefaults(context: Context) {
        val def = VisualizerParams()
        params.sensitivity = def.sensitivity
        params.smoothing = def.smoothing
        params.fftSize = def.fftSize
        params.bassWeight = def.bassWeight
        params.midWeight = def.midWeight
        params.trebleWeight = def.trebleWeight
        params.density = def.density
        params.scale = def.scale
        params.rotationSpeed = def.rotationSpeed
        params.lineWidth = def.lineWidth
        params.beatPulseScale = def.beatPulseScale
        params.trail = def.trail
        params.glow = def.glow
        params.beatShake = def.beatShake
        params.showGrid = def.showGrid
        params.showPeakCaps = def.showPeakCaps
        params.showHud = def.showHud
        params.visualStyle = def.visualStyle
        saveParams(context)
    }
}
