package com.wusper.music

import android.net.Uri

data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val uri: Uri,
    val format: String = "AUDIO",
    val mimeType: String = "",
    val sampleRate: Int = 0,
    val bitrate: Int = 0,
    val bitDepth: Int = 0,
    val isLossless: Boolean = false,
    val isDolby: Boolean = false
) {
    fun qualityBadge(): String = when {
        isDolby -> "DOLBY"
        isLossless && (sampleRate > 48000 || bitDepth >= 24) -> "HI-RES"
        isLossless -> "無損"
        bitrate >= 256_000 -> "HQ"
        else -> format
    }

    fun specLine(): String {
        val parts = mutableListOf<String>()
        if (bitDepth > 0) parts.add("${bitDepth}-bit")
        if (sampleRate > 0) {
            val khz = sampleRate / 1000.0
            parts.add(if (sampleRate % 1000 == 0) "${sampleRate / 1000} kHz" else String.format("%.1f kHz", khz))
        }
        if (bitDepth == 0 && bitrate > 0) {
            parts.add("${bitrate / 1000} kbps")
        }
        return parts.joinToString(" · ")
    }
}
