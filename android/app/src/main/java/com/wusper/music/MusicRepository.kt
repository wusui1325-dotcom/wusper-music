package com.wusper.music

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MusicRepository(private val context: Context) {

    companion object {
        const val THEME_AUTO = 0
        const val THEME_DARK = 1
        const val THEME_LIGHT = 2
    }

    private val prefs = context.getSharedPreferences("wusper_music_prefs", Context.MODE_PRIVATE)

    private fun detectLossless(ext: String, mime: String): Boolean {
        val e = ext.lowercase()
        val m = mime.lowercase()
        return e in listOf("flac", "wav", "alac", "aiff", "aif", "wv", "ape") ||
            m.contains("flac") || m.contains("alac") || m.contains("wav") || m.contains("raw")
    }

    private fun detectDolby(ext: String, mime: String): Boolean {
        val e = ext.lowercase()
        val m = mime.lowercase()
        return e in listOf("ac3", "ec3", "eac3", "ac4") ||
            m.contains("ac3") || m.contains("eac3") || m.contains("ac4") || m.contains("dolby")
    }

    suspend fun scanDeviceAudio(): List<Track> = withContext(Dispatchers.IO) {
        val result = mutableListOf<Track>()
        val cols = mutableListOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.MIME_TYPE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            cols.add(MediaStore.Audio.Media.BITRATE)
        }
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                cols.toTypedArray(),
                selection,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                val brCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.BITRATE)
                } else -1

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val duration = cursor.getLong(durCol)
                    if (duration < 1000L) continue
                    val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() } ?: "未命名曲目"
                    val rawArtist = cursor.getString(artistCol)
                    val artist = if (rawArtist.isNullOrBlank() || rawArtist == "<unknown>") "未知演出者" else rawArtist
                    val displayName = cursor.getString(nameCol) ?: ""
                    val ext = displayName.substringAfterLast('.', "AUDIO").uppercase().take(5)
                    val mime = if (mimeCol >= 0) (cursor.getString(mimeCol) ?: "") else ""
                    val bitrate = if (brCol >= 0) cursor.getInt(brCol) else 0
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)

                    result.add(
                        Track(
                            id = "ms_$id",
                            title = title,
                            artist = artist,
                            durationMs = duration,
                            uri = uri,
                            format = ext,
                            mimeType = mime,
                            bitrate = bitrate,
                            isLossless = detectLossless(ext, mime),
                            isDolby = detectDolby(ext, mime)
                        )
                    )
                }
            }
        } catch (_: SecurityException) {}
        result
    }

    suspend fun resolveDocumentUri(uri: Uri): Track = withContext(Dispatchers.IO) {
        var displayName = "音訊檔案"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) displayName = c.getString(0) ?: displayName
        }

        val ext = displayName.substringAfterLast('.', "AUDIO").uppercase().take(5)
        var title = displayName.substringBeforeLast('.')
        var artist = "本機檔案"
        var durationMs = 0L
        var mime = context.contentResolver.getType(uri) ?: ""
        var sampleRate = 0
        var bitrate = 0

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let { artist = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { durationMs = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()?.let { bitrate = it }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull()?.let { sampleRate = it }
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        if (sampleRate == 0) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val m = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                    if (m.startsWith("audio/")) {
                        mime = m
                        if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (bitrate == 0 && fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                            bitrate = fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                        }
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { extractor.release() } catch (_: Exception) {}
            }
        }

        Track(
            id = "uri_${uri.toString().hashCode()}",
            title = title,
            artist = artist,
            durationMs = durationMs,
            uri = uri,
            format = ext,
            mimeType = mime,
            sampleRate = sampleRate,
            bitrate = bitrate,
            isLossless = detectLossless(ext, mime),
            isDolby = detectDolby(ext, mime)
        )
    }

    suspend fun loadAlbumArt(uri: Uri): Bitmap? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val bytes = retriever.embeddedPicture ?: return@withContext null
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: Exception) {
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    fun getFavoriteIds(): MutableSet<String> =
        prefs.getStringSet("favorites", emptySet())?.toMutableSet() ?: mutableSetOf()

    fun saveFavoriteIds(ids: Set<String>) {
        prefs.edit().putStringSet("favorites", ids).apply()
    }

    fun getPlaylists(): MutableList<Playlist> {
        val raw = prefs.getString("playlists_json", "[]") ?: "[]"
        val out = mutableListOf<Playlist>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val id = obj.optString("id")
                val name = obj.optString("name")
                val idsJson = obj.optJSONArray("trackIds")
                val ids = mutableListOf<String>()
                if (idsJson != null) {
                    for (j in 0 until idsJson.length()) {
                        ids.add(idsJson.getString(j))
                    }
                }
                if (id.isNotBlank() && name.isNotBlank()) {
                    out.add(Playlist(id, name, ids))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    fun savePlaylists(playlists: List<Playlist>) {
        val arr = JSONArray()
        for (pl in playlists) {
            val obj = JSONObject()
            obj.put("id", pl.id)
            obj.put("name", pl.name)
            val ids = JSONArray()
            for (tid in pl.trackIds) ids.put(tid)
            obj.put("trackIds", ids)
            arr.put(obj)
        }
        prefs.edit().putString("playlists_json", arr.toString()).apply()
    }

    fun getThemeMode(): Int = prefs.getInt("theme_mode", THEME_AUTO)

    fun setThemeMode(mode: Int) {
        prefs.edit().putInt("theme_mode", mode).apply()
    }
}
