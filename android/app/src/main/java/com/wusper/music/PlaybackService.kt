package com.wusper.music

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos

data class LiveAudioSpec(
    val mimeType: String = "",
    val containerMimeType: String = "",
    val codecs: String = "",
    val decoderName: String = "",
    val sampleRate: Int = 0,
    val bitrate: Int = 0,
    val averageBitrate: Int = 0,
    val peakBitrate: Int = 0,
    val channelCount: Int = 0,
    val bitDepth: Int = 0,
    val pcmEncoding: Int = Format.NO_VALUE,
    val encoderDelay: Int = 0,
    val encoderPadding: Int = 0,
    val maxInputSize: Int = 0,
    val language: String = "",
    val audioSessionId: Int = 0,
    val isDolby: Boolean = false,
    val isLossless: Boolean = false
) {
    fun badge(): String = when {
        isDolby && (mimeType.contains("joc", true) || channelCount >= 6) -> "DOLBY ATMOS"
        isDolby -> "DOLBY"
        isLossless && (sampleRate > 48000 || bitDepth >= 24) -> "HI-RES 無損"
        isLossless -> "無損"
        bitrate >= 256_000 -> "HQ"
        else -> ""
    }

    fun liveBitrateKbps(fallbackTrackBitrateKbps: Int = 0): Int {
        val raw = when {
            bitrate > 0 -> bitrate / 1000
            averageBitrate > 0 -> averageBitrate / 1000
            peakBitrate > 0 -> peakBitrate / 1000
            fallbackTrackBitrateKbps > 0 -> fallbackTrackBitrateKbps
            else -> AudioVisualizerBus.livePcmBitrateKbps()
        }
        return raw.coerceAtLeast(0)
    }

    fun detail(): String {
        val parts = mutableListOf<String>()
        if (bitDepth > 0) parts.add("${bitDepth}-bit")
        if (sampleRate > 0) {
            val khz = sampleRate / 1000.0
            parts.add(if (sampleRate % 1000 == 0) "${sampleRate / 1000} kHz" else String.format("%.1f kHz", khz))
        }
        if (bitDepth == 0 && bitrate > 0) parts.add("${bitrate / 1000} kbps")
        if (channelCount >= 6) parts.add("${channelCount}ch")
        return parts.joinToString(" · ")
    }
}

@OptIn(UnstableApi::class)
private class VisualizerAudioBufferSink : TeeAudioProcessor.AudioBufferSink {

    @Volatile private var sampleRateHz: Int = 48000
    @Volatile private var channelCount: Int = 2
    @Volatile private var encoding: Int = C.ENCODING_PCM_16BIT
    private var monoScratch = FloatArray(0)

    private fun encodingInfo(enc: Int): Pair<Int, String> = when (enc) {
        C.ENCODING_PCM_8BIT -> 1 to "PCM 8-bit"
        C.ENCODING_PCM_16BIT -> 2 to "PCM 16-bit LE"
        C.ENCODING_PCM_24BIT -> 3 to "PCM 24-bit LE"
        C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 3 to "PCM 24-bit BE"
        C.ENCODING_PCM_32BIT -> 4 to "PCM 32-bit LE"
        C.ENCODING_PCM_32BIT_BIG_ENDIAN -> 4 to "PCM 32-bit BE"
        C.ENCODING_PCM_FLOAT -> 4 to "PCM 32-bit Float"
        else -> 0 to ""
    }

    override fun flush(sampleRateHz: Int, channelCount: Int, encoding: Int) {
        val sr = if (sampleRateHz > 0) sampleRateHz else 48000
        val ch = channelCount.coerceAtLeast(1)
        this.sampleRateHz = sr
        this.channelCount = ch
        this.encoding = encoding
        val (bps, encName) = encodingInfo(encoding)
        if (bps > 0) {
            AudioVisualizerBus.updateFormatMetadata(sr, ch, bps * 8, encName)
        }
        AudioVisualizerBus.clear()
    }

    override fun handleBuffer(buffer: ByteBuffer) {
        // Fast-path zero-cost bypass during background playback, screen off, or cover-art mode
        if (!AudioVisualizerBus.hasActiveConsumer) return

        val remaining = buffer.remaining()
        if (remaining <= 0) return

        val chCount = channelCount.coerceAtLeast(1)
        val enc = encoding
        val (bytesPerSample, encodingName) = encodingInfo(enc)
        if (bytesPerSample <= 0) return

        val dup = buffer.duplicate()
        val isBigEndian = enc == C.ENCODING_PCM_24BIT_BIG_ENDIAN || enc == C.ENCODING_PCM_32BIT_BIG_ENDIAN
        dup.order(if (isBigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)

        val frameSize = bytesPerSample * chCount
        val totalFrames = remaining / frameSize
        if (totalFrames <= 0) return

        if (monoScratch.size < totalFrames) {
            monoScratch = FloatArray(totalFrames)
        }

        val startPos = dup.position()
        val invCh = 1f / chCount
        for (frame in 0 until totalFrames) {
            val base = startPos + frame * frameSize
            var sum = 0f
            for (ch in 0 until chCount) {
                val pos = base + ch * bytesPerSample
                val sample = when (enc) {
                    C.ENCODING_PCM_8BIT -> ((dup.get(pos).toInt() and 0xFF) - 128) / 128f
                    C.ENCODING_PCM_16BIT -> dup.getShort(pos) / 32768f
                    C.ENCODING_PCM_FLOAT -> dup.getFloat(pos)
                    C.ENCODING_PCM_24BIT -> {
                        val b0 = dup.get(pos).toInt() and 0xFF
                        val b1 = dup.get(pos + 1).toInt() and 0xFF
                        val b2 = dup.get(pos + 2).toInt()
                        ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
                    }
                    C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
                        val b0 = dup.get(pos).toInt()
                        val b1 = dup.get(pos + 1).toInt() and 0xFF
                        val b2 = dup.get(pos + 2).toInt() and 0xFF
                        ((b0 shl 16) or (b1 shl 8) or b2) / 8388608f
                    }
                    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> dup.getInt(pos) / 2147483648f
                    else -> 0f
                }
                sum += sample
            }
            monoScratch[frame] = sum * invCh
        }

        AudioVisualizerBus.pushMonoSamples(
            samples = monoScratch,
            count = totalFrames,
            sampleRate = sampleRateHz,
            channels = chCount,
            bitDepth = bytesPerSample * 8,
            encodingName = encodingName
        )
    }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    companion object {
        @Volatile
        var currentLiveSpec: LiveAudioSpec = LiveAudioSpec()

        @Volatile
        private var activePlayerRef: ExoPlayer? = null

        @Volatile
        private var playerHandlerRef: Handler? = null

        fun setSkipSilence(enabled: Boolean) {
            val p = activePlayerRef ?: return
            val h = playerHandlerRef ?: Handler(p.applicationLooper).also { playerHandlerRef = it }
            h.post {
                try { p.skipSilenceEnabled = enabled } catch (_: Exception) {}
            }
        }
    }

    private var mediaSession: MediaSession? = null
    private var studioProcessor: StudioAudioProcessor? = null
    private val volumeRampHandler = Handler(Looper.getMainLooper())
    private var volumeRampRunnable: Runnable? = null

    /**
     * Hardware-level AudioFlinger output volume S-curve ramp (0 -> 1 over 96ms).
     * Because AudioTrack buffers 100-250ms of PCM ahead of hardware DAC/Bluetooth wake-up,
     * ramping player.volume directly at AudioFlinger output eliminates DAC/AMP power-on pops.
     */
    private fun triggerVolumeAntiPopRamp(player: ExoPlayer) {
        volumeRampRunnable?.let { volumeRampHandler.removeCallbacks(it) }
        val totalSteps = 16
        val stepMs = 6L // 16 * 6ms = 96ms smooth raised-cosine fade-in
        var step = 0
        try {
            player.volume = 0f
        } catch (_: Exception) {
            return
        }
        val task = object : Runnable {
            override fun run() {
                step++
                val t = (step.toDouble() / totalSteps.toDouble()).coerceIn(0.0, 1.0)
                val v = (0.5 * (1.0 - cos(PI * t))).toFloat()
                try {
                    player.volume = v
                } catch (_: Exception) {
                    return
                }
                if (step < totalSteps) {
                    volumeRampHandler.postDelayed(this, stepMs)
                }
            }
        }
        volumeRampRunnable = task
        // Hold 24ms at 0.0 volume so AudioTrack / DAC / Bluetooth codec finishes waking cleanly
        volumeRampHandler.postDelayed(task, 24L)
    }

    private fun updateSpecFromFormat(fmt: Format, sessionId: Int) {
        val mime = (fmt.sampleMimeType ?: "").lowercase()
        val isDolby = mime.contains("ac3") || mime.contains("eac3") ||
            mime.contains("ac4") || mime.contains("dolby")
        val isLossless = mime.contains("flac") || mime.contains("alac") ||
            mime.contains("raw") || mime.contains("wav") || mime.contains("aiff")
        val bitDepth = when (fmt.pcmEncoding) {
            C.ENCODING_PCM_8BIT -> 8
            C.ENCODING_PCM_16BIT -> 16
            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
            else -> 0
        }
        currentLiveSpec = currentLiveSpec.copy(
            mimeType = mime,
            containerMimeType = fmt.containerMimeType ?: currentLiveSpec.containerMimeType,
            codecs = fmt.codecs ?: "",
            sampleRate = if (fmt.sampleRate > 0) fmt.sampleRate else currentLiveSpec.sampleRate,
            bitrate = if (fmt.bitrate > 0) fmt.bitrate else currentLiveSpec.bitrate,
            averageBitrate = if (fmt.averageBitrate > 0) fmt.averageBitrate else currentLiveSpec.averageBitrate,
            peakBitrate = if (fmt.peakBitrate > 0) fmt.peakBitrate else currentLiveSpec.peakBitrate,
            channelCount = if (fmt.channelCount > 0) fmt.channelCount else currentLiveSpec.channelCount,
            bitDepth = if (bitDepth > 0) bitDepth else currentLiveSpec.bitDepth,
            pcmEncoding = if (fmt.pcmEncoding != Format.NO_VALUE) fmt.pcmEncoding else currentLiveSpec.pcmEncoding,
            encoderDelay = fmt.encoderDelay.coerceAtLeast(0),
            encoderPadding = fmt.encoderPadding.coerceAtLeast(0),
            maxInputSize = fmt.maxInputSize.coerceAtLeast(0),
            language = fmt.language ?: "",
            audioSessionId = sessionId,
            isDolby = isDolby,
            isLossless = isLossless
        )
    }

    override fun onCreate() {
        super.onCreate()
        AudioEqEngine.loadPrefs(this)

        // SPATIALIZATION_BEHAVIOR_NEVER prevents Android HAL from hot-switching spatial routing
        // at track start (a common source of pop/click) while our 32-bit M/S soundstage handles staging.
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_NEVER)
            .build()

        // StudioAudioProcessor: 32-bit float 10-band RBJ EQ + mastering DSP + anti-pop pre-roll & fade-in
        val studio = StudioAudioProcessor()
        studioProcessor = studio
        AudioEqEngine.bindStudioProcessor(studio)

        // TeeAudioProcessor passes post-mastering PCM to VisualizerAudioBufferSink (zero-cost when idle)
        val teeProcessor = TeeAudioProcessor(VisualizerAudioBufferSink())

        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(studio, teeProcessor))
                    .build()
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)

        // Audio-tuned LoadControl: larger steady-state buffer reduces CPU wakeups in background playback
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000, // minBufferMs
                60_000, // maxBufferMs
                1_500,  // bufferForPlaybackMs
                3_000   // bufferForPlaybackAfterRebufferMs
            )
            .build()

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        activePlayerRef = player
        playerHandlerRef = Handler(player.applicationLooper)
        AudioEqEngine.attachToSession(this, player.audioSessionId)
        player.skipSilenceEnabled = AudioEqEngine.skipSilence

        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long
            ) {
                currentLiveSpec = currentLiveSpec.copy(decoderName = decoderName)
            }

            override fun onAudioInputFormatChanged(
                eventTime: AnalyticsListener.EventTime,
                format: Format,
                decoderReuseEvaluation: DecoderReuseEvaluation?
            ) {
                updateSpecFromFormat(format, player.audioSessionId)
            }
        })

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                AudioVisualizerBus.setPlaybackActive(isPlaying)
                if (isPlaying) {
                    studioProcessor?.triggerAntiPopFadeIn(includePreRoll = false)
                    triggerVolumeAntiPopRamp(player)
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) {
                    studioProcessor?.triggerAntiPopFadeIn(includePreRoll = true)
                    triggerVolumeAntiPopRamp(player)
                } else {
                    studioProcessor?.triggerAntiPopFadeIn(includePreRoll = false)
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    studioProcessor?.triggerAntiPopFadeIn(includePreRoll = false)
                    triggerVolumeAntiPopRamp(player)
                }
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                AudioEqEngine.attachToSession(this@PlaybackService, audioSessionId)
                currentLiveSpec = currentLiveSpec.copy(audioSessionId = audioSessionId)
            }

            override fun onTracksChanged(tracks: Tracks) {
                currentLiveSpec = LiveAudioSpec(
                    decoderName = currentLiveSpec.decoderName,
                    audioSessionId = player.audioSessionId
                )
                for (group in tracks.groups) {
                    if (group.type == C.TRACK_TYPE_AUDIO && group.length > 0) {
                        updateSpecFromFormat(group.getTrackFormat(0), player.audioSessionId)
                        break
                    }
                }
            }
        })

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val sessionActivityPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivityPendingIntent)
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        volumeRampRunnable?.let { volumeRampHandler.removeCallbacks(it) }
        volumeRampRunnable = null
        AudioVisualizerBus.setPlaybackActive(false)
        AudioVisualizerBus.clear()
        AudioEqEngine.bindStudioProcessor(null)
        AudioEqEngine.release()
        studioProcessor = null
        mediaSession?.run {
            player.release()
            release()
        }
        activePlayerRef = null
        playerHandlerRef = null
        mediaSession = null
        super.onDestroy()
    }
}
