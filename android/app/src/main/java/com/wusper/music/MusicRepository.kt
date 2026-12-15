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

data class MediaInfoDetail(
    val rows: List<Pair<String, String>>,
    val copyText: String
)

class MusicRepository(private val context: Context) {

    companion object {
        const val THEME_AUTO = 0
        const val THEME_DARK = 1
        const val THEME_LIGHT = 2
        const val FAVORITES_PLAYLIST_ID = "__favorites__"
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
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_ADDED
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
                val albumCol = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
                val sizeCol = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                val dateCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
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
                    val rawAlbum = if (albumCol >= 0) cursor.getString(albumCol) else null
                    val album = if (rawAlbum.isNullOrBlank() || rawAlbum == "<unknown>") "" else rawAlbum
                    val displayName = cursor.getString(nameCol) ?: ""
                    val ext = displayName.substringAfterLast('.', "AUDIO").uppercase().take(5)
                    val mime = if (mimeCol >= 0) (cursor.getString(mimeCol) ?: "") else ""
                    val sizeBytes = if (sizeCol >= 0) cursor.getLong(sizeCol) else 0L
                    val dateAdded = if (dateCol >= 0) cursor.getLong(dateCol) else 0L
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
                            album = album,
                            fileName = displayName,
                            fileSizeBytes = sizeBytes,
                            dateAdded = dateAdded,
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
        var fileSizeBytes = 0L
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { c ->
            if (c.moveToFirst()) {
                displayName = c.getString(0) ?: displayName
                if (!c.isNull(1)) fileSizeBytes = c.getLong(1)
            }
        }

        val ext = displayName.substringAfterLast('.', "AUDIO").uppercase().take(5)
        var title = displayName.substringBeforeLast('.')
        var artist = "本機檔案"
        var album = ""
        var durationMs = 0L
        var mime = context.contentResolver.getType(uri) ?: ""
        var sampleRate = 0
        var bitrate = 0
        var channelCount = 0

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }?.let { title = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }?.let { artist = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.takeIf { it.isNotBlank() }?.let { album = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let { durationMs = it }
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()?.let { bitrate = it }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull()?.let { sampleRate = it }
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        if (sampleRate == 0 || channelCount == 0) {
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
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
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
            channelCount = channelCount,
            album = album,
            fileName = displayName,
            fileSizeBytes = fileSizeBytes,
            dateAdded = System.currentTimeMillis() / 1000L,
            isLossless = detectLossless(ext, mime),
            isDolby = detectDolby(ext, mime)
        )
    }

    suspend fun extractDetailedMediaInfo(track: Track, live: LiveAudioSpec): MediaInfoDetail = withContext(Dispatchers.IO) {
        var album = track.album
        var year = ""
        var genre = ""
        var sampleRate = live.sampleRate.takeIf { it > 0 } ?: track.sampleRate
        var bitrateBps = live.bitrate.takeIf { it > 0 } ?: track.bitrate
        var channels = live.channelCount.takeIf { it > 0 } ?: track.channelCount
        var bitDepth = live.bitDepth.takeIf { it > 0 } ?: track.bitDepth
        var mime = live.mimeType.ifBlank { track.mimeType }
        var fileSize = track.fileSizeBytes
        var displayName = track.fileName

        if (fileSize <= 0L || displayName.isBlank()) {
            try {
                context.contentResolver.query(
                    track.uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )?.use { c ->
                    if (c.moveToFirst()) {
                        if (displayName.isBlank()) displayName = c.getString(0) ?: ""
                        if (fileSize <= 0L && !c.isNull(1)) fileSize = c.getLong(1)
                    }
                }
            } catch (_: Exception) {}
        }

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, track.uri)
            if (album.isBlank()) album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""
            year = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR) ?: ""
            genre = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE) ?: ""
            if (bitrateBps <= 0) {
                bitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
            }
            if (sampleRate <= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                sampleRate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
            }
            if (bitDepth <= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                bitDepth = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)?.toIntOrNull() ?: 0
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        if (sampleRate <= 0 || channels <= 0 || mime.isBlank()) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, track.uri, null)
                for (i in 0 until extractor.trackCount) {
                    val fmt = extractor.getTrackFormat(i)
                    val m = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                    if (m.startsWith("audio/")) {
                        if (mime.isBlank()) mime = m
                        if (sampleRate <= 0 && fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (channels <= 0 && fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        if (bitrateBps <= 0 && fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                            bitrateBps = fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                        }
                        break
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { extractor.release() } catch (_: Exception) {}
            }
        }

        val kbps = when {
            bitrateBps > 0 -> bitrateBps / 1000
            fileSize > 0L && track.durationMs > 1000L -> ((fileSize * 8L) / track.durationMs).toInt()
            else -> 0
        }
        val pcmKbps = AudioVisualizerBus.livePcmBitrateKbps()
        val chLabel = when (channels) {
            1 -> "1 ch (Mono)"
            2 -> "2 ch (Stereo)"
            6 -> "6 ch (5.1 Surround)"
            8 -> "8 ch (7.1 Surround)"
            in 3..16 -> "$channels ch"
            else -> "未知"
        }
        val srLabel = if (sampleRate > 0) {
            val khz = if (sampleRate % 1000 == 0) "${sampleRate / 1000} kHz" else String.format("%.1f kHz", sampleRate / 1000.0)
            "$sampleRate Hz ($khz)"
        } else "未知"

        val sizeLabel = when {
            fileSize >= 1024L * 1024L * 1024L -> String.format("%.2f GB", fileSize / (1024.0 * 1024.0 * 1024.0))
            fileSize >= 1024L * 1024L -> String.format("%.2f MB", fileSize / (1024.0 * 1024.0))
            fileSize >= 1024L -> String.format("%.1f KB", fileSize / 1024.0)
            fileSize > 0L -> "$fileSize B"
            else -> "未知"
        }

        val durSec = (track.durationMs / 1000L).coerceAtLeast(0L)
        val durLabel = String.format("%d:%02d", durSec / 60, durSec % 60)
        val qualityTier = live.badge().ifBlank { track.qualityBadge() }

        val rows = mutableListOf<Pair<String, String>>()
        rows.add("曲目標題" to track.title)
        rows.add("演出者" to track.artist)
        if (album.isNotBlank()) rows.add("專輯" to album)
        if (year.isNotBlank()) rows.add("年份" to year)
        if (genre.isNotBlank()) rows.add("類型" to genre)
        rows.add("音質等級" to qualityTier)
        rows.add("格式 / MIME" to listOf(track.format, mime, live.codecs).filter { it.isNotBlank() }.joinToString(" · "))
        rows.add("即時 / 音訊碼率" to if (kbps > 0) "$kbps kbps" else "未知")
        if (pcmKbps > 0) {
            rows.add("解碼輸出 (PCM)" to "${AudioVisualizerBus.livePcmBitDepth}-bit · ${AudioVisualizerBus.livePcmSampleRate / 1000.0} kHz · $pcmKbps kbps")
        }
        rows.add("取樣率" to srLabel)
        if (bitDepth > 0) rows.add("位元深度" to "${bitDepth}-bit")
        rows.add("聲道配置" to chLabel)
        rows.add("時長" to durLabel)
        rows.add("檔案大小" to sizeLabel)
        if (displayName.isNotBlank()) rows.add("檔案名稱" to displayName)
        if (live.audioSessionId > 0) rows.add("音訊引擎" to "Media3 ExoPlayer FloatSink (Session #${live.audioSessionId})")

        val copyText = rows.joinToString("\n") { "${it.first}: ${it.second}" }
        MediaInfoDetail(rows, copyText)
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
                if (id.isNotBlank() && name.isNotBlank() && id != FAVORITES_PLAYLIST_ID) {
                    out.add(Playlist(id, name, ids))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    fun savePlaylists(playlists: List<Playlist>) {
        val arr = JSONArray()
        for (pl in playlists) {
            if (pl.id == FAVORITES_PLAYLIST_ID) continue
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

    fun isVisualizerMode(): Boolean = prefs.getBoolean("full_visualizer_mode", false)

    fun setVisualizerMode(on: Boolean) {
        prefs.edit().putBoolean("full_visualizer_mode", on).apply()
    }

    fun getSortMode(): Int = prefs.getInt("sort_mode", 0)

    fun setSortMode(mode: Int) {
        prefs.edit().putInt("sort_mode", mode).apply()
    }
}
