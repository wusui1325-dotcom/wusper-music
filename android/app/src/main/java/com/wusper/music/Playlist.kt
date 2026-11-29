package com.wusper.music

data class Playlist(
    val id: String,
    var name: String,
    val trackIds: MutableList<String> = mutableListOf()
)
