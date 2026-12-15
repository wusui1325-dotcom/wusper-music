package com.wusper.music

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import java.nio.ByteBuffer
import java.nio.ByteOrder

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
private class AudioTapProcessor : BaseAudioProcessor() {

    private var monoScratch = FloatArray(4096)

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        return when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_8BIT,
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_24BIT_BIG_ENDIAN,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_32BIT_BIG_ENDIAN,
            C.ENCODING_PCM_FLOAT -> inputAudioFormat
            else -> AudioProcessor.AudioFormat.NOT_SET
        }
    }

    override fun onFlush() {
        super.onFlush()
        AudioVisualizerBus.clear()
    }

    override fun onReset() {
        super.onReset()
        AudioVisualizerBus.clear()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        tapBuffer(inputBuffer.duplicate(), remaining)

        val out = replaceOutputBuffer(remaining)
        out.put(inputBuffer)
        out.flip()
    }

    private fun tapBuffer(buf: ByteBuffer, byteCount: Int) {
        val fmt = inputAudioFormat
        val channels = fmt.channelCount.coerceAtLeast(1)
        val encoding = fmt.encoding
        val bytesPerSample: Int
        val encodingName: String
        when (encoding) {
            C.ENCODING_PCM_8BIT -> { bytesPerSample = 1; encodingName = "PCM 8-bit" }
            C.ENCODING_PCM_16BIT -> { bytesPerSample = 2; encodingName = "PCM 16-bit LE" }
            C.ENCODING_PCM_24BIT -> { bytesPerSample = 3; encodingName = "PCM 24-bit LE" }
            C.ENCODING_PCM_24BIT_BIG_ENDIAN -> { bytesPerSample = 3; encodingName = "PCM 24-bit BE" }
            C.ENCODING_PCM_32BIT -> { bytesPerSample = 4; encodingName = "PCM 32-bit LE" }
            C.ENCODING_PCM_32BIT_BIG_ENDIAN -> { bytesPerSample = 4; encodingName = "PCM 32-bit BE" }
            C.ENCODING_PCM_FLOAT -> { bytesPerSample = 4; encodingName = "PCM 32-bit Float" }
            else -> return
        }

        val isBigEndian = encoding == C.ENCODING_PCM_24BIT_BIG_ENDIAN || encoding == C.ENCODING_PCM_32BIT_BIG_ENDIAN
        buf.order(if (isBigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN)

        val bitDepth = bytesPerSample * 8
        val frameSize = bytesPerSample * channels
        val totalFrames = byteCount / frameSize
        if (totalFrames <= 0) return

        // Contiguous 1:1 PCM capture (zero frame skipping, zero aliasing)
        if (monoScratch.size < totalFrames) {
            monoScratch = FloatArray(totalFrames)
        }

        val startPos = buf.position()
        val invCh = 1f / channels
        for (frame in 0 until totalFrames) {
            val base = startPos + frame * frameSize
            var sum = 0f
            for (ch in 0 until channels) {
                val pos = base + ch * bytesPerSample
                val sample = when (encoding) {
                    C.ENCODING_PCM_8BIT -> ((buf.get(pos).toInt() and 0xFF) - 128) / 128f
                    C.ENCODING_PCM_16BIT -> buf.getShort(pos) / 32768f
                    C.ENCODING_PCM_FLOAT -> buf.getFloat(pos)
                    C.ENCODING_PCM_24BIT -> {
                        val b0 = buf.get(pos).toInt() and 0xFF
                        val b1 = buf.get(pos + 1).toInt() and 0xFF
                        val b2 = buf.get(pos + 2).toInt()
                        ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
                    }
                    C.ENCODING_PCM_24BIT_BIG_ENDIAN -> {
                        val b0 = buf.get(pos).toInt()
                        val b1 = buf.get(pos + 1).toInt() and 0xFF
                        val b2 = buf.get(pos + 2).toInt() and 0xFF
                        ((b0 shl 16) or (b1 shl 8) or b2) / 8388608f
                    }
                    C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN -> buf.getInt(pos) / 2147483648f
                    else -> 0f
                }
                sum += sample
            }
            monoScratch[frame] = sum * invCh
        }

        AudioVisualizerBus.pushMonoSamples(
            samples = monoScratch,
            count = totalFrames,
            sampleRate = fmt.sampleRate,
            channels = channels,
            bitDepth = bitDepth,
            encodingName = encodingName
        )
    }
}

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {

    companion object {
        @Volatile
        var currentLiveSpec: LiveAudioSpec = LiveAudioSpec()
    }

    private var mediaSession: MediaSession? = null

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

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_AUTO)
            .build()

        val tapProcessor = AudioTapProcessor()

        // High-precision float/lossless output sink + zero-aliasing PCM tap for real-time FFT visualizer
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(true)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(tapProcessor))
                    .build()
            }
        }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)
            .setEnableDecoderFallback(true)

        val player = ExoPlayer.Builder(this, renderersFactory)
            .setAudioAttributes(audioAttributes, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()

        AudioEqEngine.attachToSession(this, player.audioSessionId)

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
            }

            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                AudioEqEngine.attachToSession(this@PlaybackService, audioSessionId)
                currentLiveSpec = currentLiveSpec.copy(audioSessionId = audioSessionId)
            }

            override fun onTracksChanged(tracks: Tracks) {
                // Reset per-track decoder/bitrate fields before populating new track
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
        AudioVisualizerBus.setPlaybackActive(false)
        AudioVisualizerBus.clear()
        AudioEqEngine.release()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }
}
