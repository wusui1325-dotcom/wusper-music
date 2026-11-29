package com.wusper.music

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

data class LiveAudioSpec(
    val mimeType: String = "",
    val sampleRate: Int = 0,
    val bitrate: Int = 0,
    val channelCount: Int = 0,
    val bitDepth: Int = 0,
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
class PlaybackService : MediaSessionService() {

    companion object {
        @Volatile
        var currentLiveSpec: LiveAudioSpec = LiveAudioSpec()
    }

    private var mediaSession: MediaSession? = null

    override fun onCreate() {
        super.onCreate()

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_AUTO)
            .build()

        // High-precision float/lossless output sink + extension renderer preference for Dolby/FLAC/ALAC
        val renderersFactory = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean
            ): AudioSink {
                return DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(true)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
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

        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                AudioEqEngine.attachToSession(this@PlaybackService, audioSessionId)
            }

            override fun onTracksChanged(tracks: Tracks) {
                for (group in tracks.groups) {
                    if (group.type == C.TRACK_TYPE_AUDIO && group.length > 0) {
                        val fmt = group.getTrackFormat(0)
                        val mime = (fmt.sampleMimeType ?: "").lowercase()
                        val isDolby = mime.contains("ac3") || mime.contains("eac3") ||
                            mime.contains("ac4") || mime.contains("dolby")
                        val isLossless = mime.contains("flac") || mime.contains("alac") ||
                            mime.contains("raw") || mime.contains("wav") || mime.contains("aiff")
                        val bitDepth = when (fmt.pcmEncoding) {
                            C.ENCODING_PCM_16BIT -> 16
                            C.ENCODING_PCM_24BIT, C.ENCODING_PCM_24BIT_BIG_ENDIAN -> 24
                            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_32BIT_BIG_ENDIAN, C.ENCODING_PCM_FLOAT -> 32
                            else -> 0
                        }
                        currentLiveSpec = LiveAudioSpec(
                            mimeType = mime,
                            sampleRate = if (fmt.sampleRate > 0) fmt.sampleRate else 0,
                            bitrate = if (fmt.bitrate > 0) fmt.bitrate else 0,
                            channelCount = if (fmt.channelCount > 0) fmt.channelCount else 0,
                            bitDepth = bitDepth,
                            isDolby = isDolby,
                            isLossless = isLossless
                        )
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
        AudioEqEngine.release()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        super.onDestroy()
    }
}
