package com.wusper.music

import android.content.ContentUris
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MusicRepository(private val context: Context) {

    private val prefs = context.getSharedPreferences("wusper_music_prefs", Context.MODE_PRIVATE)

    suspend fun scanDeviceAudio(): List<Track> = withContext(Dispatchers.IO) {
        val result = mutableListOf<Track>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val duration = cursor.getLong(durCol)
                    if (duration < 1000L) continue
                    val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() } ?: "未命名曲目"
                    val rawArtist = cursor.getString(artistCol)
                    val artist = if (rawArtist.isNullOrBlank() || rawArtist == "<unknown>") "未知演出者" else rawArtist
                    val displayName = cursor.getString(nameCol) ?: ""
                    val ext = displayName.substringAfterLast('.', "AUDIO").uppercase().take(5)
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)

                    result.add(
                        Track(
                            id = "ms_$id",
                            title = title,
                            artist = artist,
                            durationMs = duration,
                            uri = uri,
                            format = ext
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
            // Permission not yet granted
        }
        result
    }

    suspend fun resolveDocumentUri(uri: Uri): Track = withContext(Dispatchers.IO) {
        var displayName = "音訊檔案"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                displayName = c.getString(0) ?: displayName
            }
        }

        val ext = displayName.substringAfterLast('.', "AUDIO").uppercase().take(5)
        var title = displayName.substringBeforeLast('.')
        var artist = "本機檔案"
        var durationMs = 0L

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let {
                title = it
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let {
                artist = it
            }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let {
                durationMs = it
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        Track(
            id = "uri_${uri.toString().hashCode()}",
            title = title,
            artist = artist,
            durationMs = durationMs,
            uri = uri,
            format = ext
        )
    }

    fun getFavoriteIds(): MutableSet<String> {
        return prefs.getStringSet("favorites", emptySet())?.toMutableSet() ?: mutableSetOf()
    }

    fun saveFavoriteIds(ids: Set<String>) {
        prefs.edit().putStringSet("favorites", ids).apply()
    }

    fun isLightTheme(): Boolean = prefs.getBoolean("light_theme", false)

    fun setLightTheme(light: Boolean) {
        prefs.edit().putBoolean("light_theme", light).apply()
    }
}
