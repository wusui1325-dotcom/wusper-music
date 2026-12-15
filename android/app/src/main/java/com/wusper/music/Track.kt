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
    val channelCount: Int = 0,
    val album: String = "",
    val fileName: String = "",
    val fileSizeBytes: Long = 0L,
    val dateAdded: Long = 0L,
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

    fun effectiveBitrateKbps(): Int {
        if (bitrate > 0) return bitrate / 1000
        if (fileSizeBytes > 0L && durationMs > 1000L) {
            return ((fileSizeBytes * 8L) / durationMs).toInt()
        }
        return 0
    }

    fun specLine(): String {
        val parts = mutableListOf<String>()
        if (bitDepth > 0) parts.add("${bitDepth}-bit")
        if (sampleRate > 0) {
            val khz = sampleRate / 1000.0
            parts.add(if (sampleRate % 1000 == 0) "${sampleRate / 1000} kHz" else String.format("%.1f kHz", khz))
        }
        val kbps = effectiveBitrateKbps()
        if (bitDepth == 0 && kbps > 0) {
            parts.add("$kbps kbps")
        }
        return parts.joinToString(" · ")
    }
}
