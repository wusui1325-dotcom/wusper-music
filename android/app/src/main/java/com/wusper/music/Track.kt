package com.wusper.music

import android.net.Uri

data class Track(
    val id: String,
    val title: String,
    val artist: String,
    val durationMs: Long,
    val uri: Uri,
    val format: String = "AUDIO"
)
