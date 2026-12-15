package com.wusper.music

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MediaInfoSection(
    val title: String,
    val rows: List<Pair<String, String>>
)

data class MediaInfoDetail(
    val sections: List<MediaInfoSection>,
    val summaryBadge: String,
    val copyText: String
)

private data class BinaryAudioProbe(
    var container: String = "",
    var bitrateMode: String = "",
    var bitDepth: Int = 0,
    var sampleRate: Int = 0,
    var channels: Int = 0,
    var totalSamples: Long = 0L,
    val extraAudioSpecs: MutableList<Pair<String, String>> = mutableListOf(),
    val extraTags: MutableMap<String, String> = LinkedHashMap()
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

    private fun readUint16BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun readUint24BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 16) or ((b[off + 1].toInt() and 0xFF) shl 8) or (b[off + 2].toInt() and 0xFF)

    private fun readUint16LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readUint32LE(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24)

    private fun probeBinaryHeader(uri: Uri): BinaryAudioProbe {
        val probe = BinaryAudioProbe()
        val buf = ByteArray(65536)
        val n = try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                var total = 0
                while (total < buf.size) {
                    val r = stream.read(buf, total, buf.size - total)
                    if (r <= 0) break
                    total += r
                }
                total
            } ?: 0
        } catch (_: Exception) {
            0
        }
        if (n < 12) return probe

        val ascii4 = String(buf, 0, 4, StandardCharsets.ISO_8859_1)

        // 1. FLAC native container (fLaC)
        if (ascii4 == "fLaC") {
            probe.container = "FLAC (Native Free Lossless Audio Codec)"
            probe.bitrateMode = "Variable (Lossless VBR)"
            var pos = 4
            while (pos + 4 <= n) {
                val hdr = buf[pos].toInt() and 0xFF
                val isLast = (hdr and 0x80) != 0
                val blockType = hdr and 0x7F
                val blockLen = readUint24BE(buf, pos + 1)
                pos += 4
                if (pos + blockLen > n) break

                if (blockType == 0 && blockLen >= 34) {
                    // STREAMINFO
                    val minBlock = readUint16BE(buf, pos)
                    val maxBlock = readUint16BE(buf, pos + 2)
                    val minFrame = readUint24BE(buf, pos + 4)
                    val maxFrame = readUint24BE(buf, pos + 7)
                    val b10 = buf[pos + 10].toLong() and 0xFFL
                    val b11 = buf[pos + 11].toLong() and 0xFFL
                    val b12 = buf[pos + 12].toLong() and 0xFFL
                    val b13 = buf[pos + 13].toLong() and 0xFFL
                    val b14 = buf[pos + 14].toLong() and 0xFFL
                    val b15 = buf[pos + 15].toLong() and 0xFFL
                    val b16 = buf[pos + 16].toLong() and 0xFFL
                    val b17 = buf[pos + 17].toLong() and 0xFFL

                    val sr = ((b10 shl 12) or (b11 shl 4) or (b12 shr 4)).toInt()
                    val ch = (((b12 shr 1) and 0x07L) + 1L).toInt()
                    val bps = ((((b12 and 0x01L) shl 4) or (b13 shr 4)) + 1L).toInt()
                    val totalSamples = ((b13 and 0x0FL) shl 32) or (b14 shl 24) or (b15 shl 16) or (b16 shl 8) or b17

                    probe.sampleRate = sr
                    probe.channels = ch
                    probe.bitDepth = bps
                    probe.totalSamples = totalSamples
                    probe.extraAudioSpecs.add("FLAC Block Size" to "$minBlock – $maxBlock samples")
                    if (minFrame > 0 || maxFrame > 0) {
                        probe.extraAudioSpecs.add("FLAC Frame Size" to "$minFrame – $maxFrame bytes")
                    }
                    val md5Hex = buildString {
                        for (k in 0 until 16) {
                            append(String.format("%02X", buf[pos + 18 + k].toInt() and 0xFF))
                        }
                    }
                    if (md5Hex != "00000000000000000000000000000000") {
                        probe.extraAudioSpecs.add("Audio MD5 Signature" to md5Hex)
                    }
                } else if (blockType == 4 && blockLen >= 8) {
                    // VORBIS_COMMENT
                    try {
                        var vp = pos
                        val vendorLen = readUint32LE(buf, vp).toInt()
                        vp += 4
                        if (vendorLen in 1..256 && vp + vendorLen <= pos + blockLen) {
                            val vendor = String(buf, vp, vendorLen, StandardCharsets.UTF_8).trim()
                            if (vendor.isNotBlank()) probe.extraTags["Writing Library"] = vendor
                            vp += vendorLen
                        }
                        if (vp + 4 <= pos + blockLen) {
                            val commentCount = readUint32LE(buf, vp).toInt().coerceIn(0, 64)
                            vp += 4
                            for (c in 0 until commentCount) {
                                if (vp + 4 > pos + blockLen) break
                                val cLen = readUint32LE(buf, vp).toInt()
                                vp += 4
                                if (cLen <= 0 || vp + cLen > pos + blockLen) break
                                val entry = String(buf, vp, cLen, StandardCharsets.UTF_8)
                                vp += cLen
                                val eq = entry.indexOf('=')
                                if (eq > 0) {
                                    val key = entry.substring(0, eq).uppercase(Locale.US)
                                    val value = entry.substring(eq + 1).trim()
                                    if (value.isNotBlank() && key in setOf(
                                            "ENCODER", "REPLAYGAIN_TRACK_GAIN", "REPLAYGAIN_TRACK_PEAK",
                                            "REPLAYGAIN_ALBUM_GAIN", "REPLAYGAIN_ALBUM_PEAK",
                                            "ISRC", "COPYRIGHT", "LABEL", "ORGANIZATION", "PUBLISHER",
                                            "CATALOGNUMBER", "COMMENT", "DESCRIPTION", "DYNAMIC_RANGE"
                                        )
                                    ) {
                                        probe.extraTags[key] = value
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                pos += blockLen
                if (isLast) break
            }
            return probe
        }

        // 2. RIFF / WAVE
        if (ascii4 == "RIFF" && String(buf, 8, 4, StandardCharsets.ISO_8859_1) == "WAVE") {
            probe.container = "RIFF / WAVE (Microsoft WAV)"
            probe.bitrateMode = "Constant (Uncompressed PCM)"
            var pos = 12
            while (pos + 8 <= n) {
                val cid = String(buf, pos, 4, StandardCharsets.ISO_8859_1)
                val cSize = readUint32LE(buf, pos + 4).toInt()
                pos += 8
                if (cid == "fmt " && cSize >= 16 && pos + 16 <= n) {
                    val fmtTag = readUint16LE(buf, pos)
                    val ch = readUint16LE(buf, pos + 2)
                    val sr = readUint32LE(buf, pos + 4).toInt()
                    val byteRate = readUint32LE(buf, pos + 8)
                    val blockAlign = readUint16LE(buf, pos + 12)
                    val bps = readUint16LE(buf, pos + 14)
                    probe.channels = ch
                    probe.sampleRate = sr
                    probe.bitDepth = bps
                    val fmtName = when (fmtTag) {
                        0x0001 -> "PCM Linear (0x0001)"
                        0x0003 -> "IEEE 754 Float (0x0003)"
                        0xFFFE -> "WAVE_FORMAT_EXTENSIBLE (0xFFFE)"
                        else -> String.format("0x%04X", fmtTag)
                    }
                    probe.extraAudioSpecs.add("WAV Format Tag" to fmtName)
                    probe.extraAudioSpecs.add("Byte Rate / Block Align" to "${NumberFormat.getInstance().format(byteRate)} B/s · $blockAlign bytes")
                    break
                }
                if (cSize < 0) break
                pos += cSize + (cSize and 1)
            }
            return probe
        }

        // 3. ISO Base Media / MP4 / M4A / ALAC
        if (n >= 12 && String(buf, 4, 4, StandardCharsets.ISO_8859_1) == "ftyp") {
            val majorBrand = String(buf, 8, 4, StandardCharsets.ISO_8859_1).trim()
            val boxSize = ((buf[0].toInt() and 0xFF) shl 24) or ((buf[1].toInt() and 0xFF) shl 16) or
                ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
            val compat = mutableListOf<String>()
            var cp = 16
            while (cp + 4 <= minOf(boxSize, n) && compat.size < 6) {
                val br = String(buf, cp, 4, StandardCharsets.ISO_8859_1).trim()
                if (br.isNotBlank()) compat.add(br)
                cp += 4
            }
            probe.container = "MPEG-4 / ISO BMFF (Major Brand: $majorBrand)"
            if (compat.isNotEmpty()) {
                probe.extraAudioSpecs.add("Compatible Brands" to compat.joinToString(", "))
            }
            return probe
        }

        // 4. Ogg (Opus / Vorbis / Ogg FLAC)
        if (ascii4 == "OggS") {
            val headStr = String(buf, 0, minOf(n, 256), StandardCharsets.ISO_8859_1)
            probe.container = when {
                headStr.contains("OpusHead") -> "Ogg (Opus)"
                headStr.contains("vorbis") -> "Ogg (Vorbis)"
                headStr.contains("FLAC") -> "Ogg (FLAC)"
                else -> "Ogg Container"
            }
            probe.bitrateMode = "Variable (VBR)"
            return probe
        }

        // 5. AIFF / Matroska / WebM / AC-3 / E-AC-3
        if (ascii4 == "FORM" && String(buf, 8, 4, StandardCharsets.ISO_8859_1).startsWith("AIF")) {
            probe.container = "IFF / AIFF (Apple Audio Interchange)"
            probe.bitrateMode = "Constant (Uncompressed PCM)"
            return probe
        }
        if ((buf[0].toInt() and 0xFF) == 0x1A && (buf[1].toInt() and 0xFF) == 0x45 &&
            (buf[2].toInt() and 0xFF) == 0xDF && (buf[3].toInt() and 0xFF) == 0xA3
        ) {
            probe.container = "Matroska / WebM (EBML)"
            return probe
        }
        if ((buf[0].toInt() and 0xFF) == 0x0B && (buf[1].toInt() and 0xFF) == 0x77) {
            probe.container = "Dolby Digital Elementary Stream (AC-3 / E-AC-3)"
            return probe
        }

        // 6. ID3v2 / Raw MPEG Audio (MP3)
        var mp3ScanStart = 0
        if (ascii4.startsWith("ID3") && n >= 10) {
            val id3Major = buf[3].toInt() and 0xFF
            val id3Rev = buf[4].toInt() and 0xFF
            val tagSize = ((buf[6].toInt() and 0x7F) shl 21) or
                ((buf[7].toInt() and 0x7F) shl 14) or
                ((buf[8].toInt() and 0x7F) shl 7) or
                (buf[9].toInt() and 0x7F)
            probe.container = "MPEG Audio (ID3v2.$id3Major.$id3Rev)"
            mp3ScanStart = (10 + tagSize).coerceAtMost(n - 4)
        }
        // Scan for MPEG frame sync (11 set bits: 0xFF 0xE0)
        var s = mp3ScanStart.coerceAtLeast(0)
        val scanLimit = minOf(n - 4, s + 4096)
        while (s < scanLimit) {
            val b0 = buf[s].toInt() and 0xFF
            val b1 = buf[s + 1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                val verBits = (b1 shr 3) and 0x03
                val layerBits = (b1 shr 1) and 0x03
                val crcOff = (b1 and 0x01) == 1
                val b3 = buf[s + 3].toInt() and 0xFF
                val chModeBits = (b3 shr 6) and 0x03
                val verStr = when (verBits) {
                    3 -> "MPEG-1"; 2 -> "MPEG-2"; 0 -> "MPEG-2.5"; else -> "MPEG"
                }
                val layerStr = when (layerBits) {
                    1 -> "Layer III (MP3)"; 2 -> "Layer II"; 3 -> "Layer I"; else -> "Audio"
                }
                val chMode = when (chModeBits) {
                    0 -> "Stereo"; 1 -> "Joint Stereo (MS/IS)"; 2 -> "Dual Channel"; else -> "Mono"
                }
                if (probe.container.isBlank()) probe.container = "MPEG Audio Elementary Stream"
                probe.extraAudioSpecs.add("MPEG Frame Header" to "$verStr $layerStr · $chMode · CRC ${if (crcOff) "Off" else "On"}")
                val tailStr = String(buf, s, minOf(256, n - s), StandardCharsets.ISO_8859_1)
                probe.bitrateMode = when {
                    tailStr.contains("Xing") || tailStr.contains("VBRI") -> "Variable (VBR — Xing/VBRI Header)"
                    tailStr.contains("Info") -> "Constant (CBR — LAME Info Header)"
                    else -> "Constant / Variable (MPEG Audio)"
                }
                val lameIdx = tailStr.indexOf("LAME")
                if (lameIdx >= 0 && lameIdx + 9 <= tailStr.length) {
                    probe.extraTags["Writing Library"] = tailStr.substring(lameIdx, minOf(lameIdx + 12, tailStr.length))
                        .takeWhile { it.code in 32..126 }
                }
                break
            }
            s++
        }

        return probe
    }

    private fun friendlyCodecName(mime: String, formatExt: String): String {
        val m = mime.lowercase(Locale.US)
        return when {
            m.contains("eac3-joc") -> "E-AC-3 JOC (Dolby Digital Plus with Dolby Atmos)"
            m.contains("eac3") -> "E-AC-3 (Dolby Digital Plus)"
            m.contains("ac3") -> "AC-3 (Dolby Digital)"
            m.contains("ac4") -> "AC-4 (Dolby AC-4)"
            m.contains("flac") -> "FLAC (Free Lossless Audio Codec)"
            m.contains("alac") -> "ALAC (Apple Lossless Audio Codec)"
            m.contains("mp4a") || m.contains("aac") -> "AAC (Advanced Audio Coding)"
            m.contains("mpeg") -> "MPEG Audio Layer 3 (MP3)"
            m.contains("opus") -> "Opus (RFC 6716)"
            m.contains("vorbis") -> "Vorbis (Xiph.Org)"
            m.contains("raw") || m.contains("wav") -> "Linear PCM (Uncompressed)"
            else -> formatExt.ifBlank { "Audio Stream" }
        }
    }

    suspend fun extractDetailedMediaInfo(track: Track, live: LiveAudioSpec): MediaInfoDetail = withContext(Dispatchers.IO) {
        val numFmt = NumberFormat.getIntegerInstance(Locale.US)
        val probe = probeBinaryHeader(track.uri)

        var displayName = track.fileName
        var fileSize = track.fileSizeBytes
        var relativePath = ""
        var dateModifiedSec = 0L
        var dateAddedSec = track.dateAdded

        // Query OpenableColumns + MediaStore extra path/date metadata
        try {
            val queryCols = mutableListOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            val isMediaStore = track.uri.authority == MediaStore.AUTHORITY
            if (isMediaStore) {
                queryCols.add(MediaStore.Audio.Media.DATE_MODIFIED)
                queryCols.add(MediaStore.Audio.Media.DATE_ADDED)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    queryCols.add(MediaStore.Audio.Media.RELATIVE_PATH)
                }
            }
            context.contentResolver.query(track.uri, queryCols.toTypedArray(), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    if (displayName.isBlank()) displayName = c.getString(0) ?: ""
                    if (fileSize <= 0L && !c.isNull(1)) fileSize = c.getLong(1)
                    if (isMediaStore) {
                        val modIdx = c.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)
                        val addIdx = c.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
                        if (modIdx >= 0 && !c.isNull(modIdx)) dateModifiedSec = c.getLong(modIdx)
                        if (addIdx >= 0 && !c.isNull(addIdx) && dateAddedSec <= 0L) dateAddedSec = c.getLong(addIdx)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            val relIdx = c.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                            if (relIdx >= 0 && !c.isNull(relIdx)) relativePath = c.getString(relIdx) ?: ""
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        // Full MediaMetadataRetriever tag extraction + Embedded Cover Art spec
        var album = track.album
        var albumArtist = ""
        var composer = ""
        var writer = ""
        var author = ""
        var genre = ""
        var year = ""
        var dateTag = ""
        var cdTrackNumber = ""
        var discNumber = ""
        var compilation = ""
        var durationMs = track.durationMs
        var retrieverBitrateBps = 0
        var retrieverSr = 0
        var retrieverBits = 0
        var coverArtSpec = "無內嵌封面"

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, track.uri)
            if (album.isBlank()) album = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""
            albumArtist = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST) ?: ""
            composer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPOSER) ?: ""
            writer = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_WRITER) ?: ""
            author = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_AUTHOR) ?: ""
            genre = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE) ?: ""
            year = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR) ?: ""
            dateTag = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE) ?: ""
            cdTrackNumber = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER) ?: ""
            discNumber = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DISC_NUMBER) ?: ""
            compilation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COMPILATION) ?: ""
            if (durationMs <= 0L) {
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            }
            retrieverBitrateBps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                retrieverSr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
                retrieverBits = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITS_PER_SAMPLE)?.toIntOrNull() ?: 0
            }
            val pic = retriever.embeddedPicture
            if (pic != null && pic.isNotEmpty()) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(pic, 0, pic.size, opts)
                val imgMime = opts.outMimeType ?: "image/*"
                val kb = String.format(Locale.US, "%.1f KB", pic.size / 1024.0)
                coverArtSpec = if (opts.outWidth > 0 && opts.outHeight > 0) {
                    "${opts.outWidth} × ${opts.outHeight} px · $imgMime · $kb"
                } else {
                    "$imgMime · $kb"
                }
            }
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }

        // MediaExtractor deep container & MediaFormat inspection
        var extractorTrackCount = 0
        var extractorMime = ""
        var extractorSr = 0
        var extractorCh = 0
        var extractorBitrate = 0
        var extractorMaxInput = 0
        var extractorAacProfile = -1
        var extractorChannelMask = 0
        var extractorEncDelay = 0
        var extractorEncPadding = 0
        var rawMediaFormatStr = ""

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, track.uri, null)
            extractorTrackCount = extractor.trackCount
            for (i in 0 until extractorTrackCount) {
                val fmt = extractor.getTrackFormat(i)
                val m = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (m.startsWith("audio/")) {
                    extractorMime = m
                    rawMediaFormatStr = fmt.toString()
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) extractorSr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) extractorCh = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) extractorBitrate = fmt.getInteger(MediaFormat.KEY_BIT_RATE)
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) extractorMaxInput = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                    if (fmt.containsKey(MediaFormat.KEY_AAC_PROFILE)) extractorAacProfile = fmt.getInteger(MediaFormat.KEY_AAC_PROFILE)
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_MASK)) extractorChannelMask = fmt.getInteger(MediaFormat.KEY_CHANNEL_MASK)
                    if (fmt.containsKey(MediaFormat.KEY_ENCODER_DELAY)) extractorEncDelay = fmt.getInteger(MediaFormat.KEY_ENCODER_DELAY)
                    if (fmt.containsKey(MediaFormat.KEY_ENCODER_PADDING)) extractorEncPadding = fmt.getInteger(MediaFormat.KEY_ENCODER_PADDING)
                    break
                }
            }
        } catch (_: Exception) {
        } finally {
            try { extractor.release() } catch (_: Exception) {}
        }

        // Consolidate best technical values
        val mime = listOf(live.mimeType, extractorMime, track.mimeType).firstOrNull { it.isNotBlank() } ?: ""
        val sampleRate = listOf(probe.sampleRate, live.sampleRate, extractorSr, retrieverSr, track.sampleRate).firstOrNull { it > 0 } ?: 0
        val channels = listOf(probe.channels, live.channelCount, extractorCh, track.channelCount).firstOrNull { it > 0 } ?: 0
        val bitDepth = listOf(probe.bitDepth, live.bitDepth, retrieverBits, track.bitDepth).firstOrNull { it > 0 } ?: 0
        val streamBitrateBps = listOf(live.bitrate, live.averageBitrate, extractorBitrate, retrieverBitrateBps, track.bitrate).firstOrNull { it > 0 } ?: 0
        val overallBitrateBps = if (fileSize > 0L && durationMs > 1000L) (fileSize * 8000L / durationMs) else streamBitrateBps.toLong()
        val effectiveKbps = ((if (streamBitrateBps > 0) streamBitrateBps.toLong() else overallBitrateBps) / 1000L).toInt()
        val uncompressedPcmBps = if (sampleRate > 0 && channels > 0 && bitDepth > 0) {
            sampleRate.toLong() * channels * bitDepth
        } else 0L

        val totalSamples = when {
            probe.totalSamples > 0L -> probe.totalSamples
            sampleRate > 0 && durationMs > 0L -> (sampleRate.toLong() * durationMs) / 1000L
            else -> 0L
        }

        val chLabel = when (channels) {
            1 -> "1 channel (Mono: C)"
            2 -> "2 channels (Stereo: L R)"
            3 -> "3 channels (2.1: L R LFE)"
            4 -> "4 channels (Quad: L R Ls Rs)"
            6 -> "6 channels (5.1 Surround: L R C LFE Ls Rs)"
            8 -> "8 channels (7.1 / 5.1.2 Surround)"
            in 1..32 -> "$channels channels"
            else -> "未知"
        }

        val srLabel = if (sampleRate > 0) {
            val khz = if (sampleRate % 1000 == 0) "${sampleRate / 1000} kHz" else String.format(Locale.US, "%.1f kHz", sampleRate / 1000.0)
            val nyq = String.format(Locale.US, "%.1f kHz", sampleRate / 2000.0)
            "${numFmt.format(sampleRate)} Hz ($khz · Nyquist $nyq)"
        } else "未知"

        val sizeLabel = when {
            fileSize >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB (%s bytes)", fileSize / (1024.0 * 1024.0 * 1024.0), numFmt.format(fileSize))
            fileSize >= 1024L * 1024L -> String.format(Locale.US, "%.2f MB (%s bytes)", fileSize / (1024.0 * 1024.0), numFmt.format(fileSize))
            fileSize >= 1024L -> String.format(Locale.US, "%.1f KB (%s bytes)", fileSize / 1024.0, numFmt.format(fileSize))
            fileSize > 0L -> "${numFmt.format(fileSize)} bytes"
            else -> "未知"
        }

        val durMs = durationMs.coerceAtLeast(0L)
        val mins = durMs / 60000L
        val secs = (durMs % 60000L) / 1000L
        val msRem = durMs % 1000L
        val durLabel = String.format(Locale.US, "%dm %02ds %03dms (%s ms)", mins, secs, msRem, numFmt.format(durMs))

        val qualityTier = live.badge().ifBlank { track.qualityBadge() }.ifBlank { "STANDARD" }
        val dateFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

        // Section 1: General
        val generalRows = mutableListOf<Pair<String, String>>()
        if (displayName.isNotBlank()) generalRows.add("Complete Name" to displayName)
        if (relativePath.isNotBlank()) {
            generalRows.add("Directory Path" to relativePath)
        } else {
            generalRows.add("Source URI" to "${track.uri.scheme ?: "content"}://${track.uri.authority ?: ""}")
        }
        val containerDesc = probe.container.ifBlank {
            live.containerMimeType.ifBlank { track.format.ifBlank { "Unknown" } }
        }
        generalRows.add("Container / Format" to containerDesc)
        generalRows.add("Quality Tier" to qualityTier)
        generalRows.add("File Size" to sizeLabel)
        generalRows.add("Duration" to durLabel)
        if (overallBitrateBps > 0L) {
            generalRows.add("Overall Bit Rate" to "${overallBitrateBps / 1000L} kbps (${numFmt.format(overallBitrateBps)} bps)")
        }
        val brMode = probe.bitrateMode.ifBlank {
            when {
                live.isLossless || track.isLossless -> "Variable (Lossless VBR)"
                live.peakBitrate > 0 && live.averageBitrate > 0 && live.peakBitrate != live.averageBitrate -> "Variable (VBR)"
                else -> "Constant / Variable"
            }
        }
        generalRows.add("Bit Rate Mode" to brMode)
        if (uncompressedPcmBps > 0L && overallBitrateBps > 0L) {
            val ratio = (overallBitrateBps.toDouble() / uncompressedPcmBps.toDouble()) * 100.0
            generalRows.add(
                "Compression Ratio" to String.format(
                    Locale.US,
                    "%.1f%% (vs %s kbps PCM)",
                    ratio,
                    numFmt.format(uncompressedPcmBps / 1000L)
                )
            )
        }
        generalRows.add("Embedded Cover Art" to coverArtSpec)
        if (extractorTrackCount > 0) generalRows.add("Container Streams" to "$extractorTrackCount track(s)")
        if (dateModifiedSec > 0L) generalRows.add("Last Modified" to dateFmt.format(Date(dateModifiedSec * 1000L)))
        if (dateAddedSec > 0L) generalRows.add("Date Indexed" to dateFmt.format(Date(dateAddedSec * 1000L)))

        // Section 2: Audio Stream
        val audioRows = mutableListOf<Pair<String, String>>()
        audioRows.add("Format / Codec" to friendlyCodecName(mime, track.format))
        val codecMeta = listOf(mime, live.codecs).filter { it.isNotBlank() }.joinToString(" · ")
        if (codecMeta.isNotBlank()) audioRows.add("MIME / Codec ID" to codecMeta)
        if (extractorAacProfile >= 0) {
            val profileName = when (extractorAacProfile) {
                2 -> "AAC LC (Low Complexity)"
                5 -> "HE-AAC (SBR)"
                29 -> "HE-AAC v2 (SBR + PS)"
                39 -> "AAC ELD"
                else -> "Profile #$extractorAacProfile"
            }
            audioRows.add("AAC Profile" to profileName)
        }
        if (effectiveKbps > 0) {
            val brParts = mutableListOf("$effectiveKbps kbps")
            if (live.averageBitrate > 0 && live.averageBitrate / 1000 != effectiveKbps) {
                brParts.add("Avg ${live.averageBitrate / 1000} kbps")
            }
            if (live.peakBitrate > 0) {
                brParts.add("Peak ${live.peakBitrate / 1000} kbps")
            }
            audioRows.add("Stream Bit Rate" to brParts.joinToString(" · "))
        }
        audioRows.add("Sampling Rate" to srLabel)
        if (bitDepth > 0) {
            val dynRange = String.format(Locale.US, "%.1f dB theoretical", bitDepth * 6.0206)
            audioRows.add("Bit Depth" to "${bitDepth}-bit ($dynRange)")
        }
        val chMaskNote = if (extractorChannelMask != 0) String.format(Locale.US, " · Mask 0x%X", extractorChannelMask) else ""
        audioRows.add("Channel Layout" to "$chLabel$chMaskNote")
        if (totalSamples > 0L) {
            audioRows.add("Total Samples" to "${numFmt.format(totalSamples)} samples")
        }
        for (spec in probe.extraAudioSpecs) {
            audioRows.add(spec)
        }
        val encDelay = live.encoderDelay.takeIf { it > 0 } ?: extractorEncDelay
        val encPadding = live.encoderPadding.takeIf { it > 0 } ?: extractorEncPadding
        if (encDelay > 0 || encPadding > 0) {
            audioRows.add("Gapless Delay / Padding" to "$encDelay / $encPadding samples")
        }
        val maxIn = live.maxInputSize.takeIf { it > 0 } ?: extractorMaxInput
        if (maxIn > 0) {
            audioRows.add("Max Input Buffer" to "${numFmt.format(maxIn)} bytes")
        }
        if (live.language.isNotBlank()) audioRows.add("Stream Language" to live.language)

        // Section 3: Playback & DSP Pipeline
        val dspRows = mutableListOf<Pair<String, String>>()
        dspRows.add("Active Decoder" to live.decoderName.ifBlank { "Media3 Platform / Software Decoder" })
        val pcmKbps = AudioVisualizerBus.livePcmBitrateKbps()
        if (pcmKbps > 0) {
            val encTag = AudioVisualizerBus.livePcmEncodingName.ifBlank { "${AudioVisualizerBus.livePcmBitDepth}-bit PCM" }
            dspRows.add(
                "Live Decoded PCM" to "$encTag · ${numFmt.format(AudioVisualizerBus.livePcmSampleRate)} Hz · ${AudioVisualizerBus.livePcmChannels}ch · ${numFmt.format(pcmKbps)} kbps"
            )
        }
        if (AudioVisualizerBus.isPlaybackActive && AudioVisualizerBus.liveRmsDb > -95f) {
            dspRows.add(
                "Live Signal Level" to String.format(
                    Locale.US,
                    "RMS %.1f dBFS · Peak %.1f dBFS",
                    AudioVisualizerBus.liveRmsDb,
                    AudioVisualizerBus.livePeakDb
                )
            )
        }
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val nativeSr = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            val nativeBuf = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
            if (!nativeSr.isNullOrBlank() || !nativeBuf.isNullOrBlank()) {
                dspRows.add("Hardware AudioTrack HAL" to "${nativeSr ?: "--"} Hz · ${nativeBuf ?: "--"} frames/buf")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val sp = am.spatializer
                val spState = when {
                    sp.isEnabled && sp.isAvailable -> "Available & Active (Level ${sp.immersiveAudioLevel})"
                    sp.isAvailable -> "Available (Disabled)"
                    else -> "Not Supported on Output"
                }
                dspRows.add("Android Spatializer" to spState)
            }
        } catch (_: Exception) {}
        val eqSummary = if (AudioEqEngine.enabled) {
            val bands = AudioEqEngine.gainsDb.joinToString(" / ") { String.format(Locale.US, "%+.1f", it) }
            "ON (${AudioEqEngine.currentLabel()}) · [$bands] dB"
        } else {
            "OFF (Bypassed)"
        }
        dspRows.add("5-Band Equalizer DSP" to eqSummary)
        dspRows.add(
            "AudioSink Engine" to "Media3 ExoPlayer FloatSink · Tap #${AudioVisualizerBus.totalPacketsTapped}" +
                if (live.audioSessionId > 0) " · Session #${live.audioSessionId}" else ""
        )

        // Section 4: Metadata Tags
        val tagRows = mutableListOf<Pair<String, String>>()
        tagRows.add("Title" to track.title)
        tagRows.add("Artist" to track.artist)
        if (album.isNotBlank()) tagRows.add("Album" to album)
        if (albumArtist.isNotBlank() && albumArtist != track.artist) tagRows.add("Album Artist" to albumArtist)
        if (cdTrackNumber.isNotBlank()) tagRows.add("Track Number" to cdTrackNumber)
        if (discNumber.isNotBlank()) tagRows.add("Disc Number" to discNumber)
        if (year.isNotBlank()) tagRows.add("Year" to year)
        if (dateTag.isNotBlank() && dateTag != year) tagRows.add("Recording Date" to dateTag)
        if (genre.isNotBlank()) tagRows.add("Genre" to genre)
        if (composer.isNotBlank()) tagRows.add("Composer" to composer)
        if (writer.isNotBlank()) tagRows.add("Writer / Lyricist" to writer)
        if (author.isNotBlank() && author != track.artist) tagRows.add("Author" to author)
        if (compilation.isNotBlank()) tagRows.add("Compilation" to compilation)
        for ((k, v) in probe.extraTags) {
            tagRows.add(k to v)
        }

        val sections = mutableListOf(
            MediaInfoSection("GENERAL · 檔案與容器", generalRows),
            MediaInfoSection("AUDIO STREAM · 音訊串流規格", audioRows),
            MediaInfoSection("PLAYBACK & DSP · 解碼與輸出管線", dspRows),
            MediaInfoSection("METADATA TAGS · 中繼資料標籤", tagRows)
        )

        if (rawMediaFormatStr.isNotBlank()) {
            sections.add(
                MediaInfoSection(
                    "RAW MEDIAFORMAT · 原始解碼鍵值",
                    listOf("MediaExtractor Format" to rawMediaFormatStr)
                )
            )
        }

        val summaryParts = mutableListOf<String>()
        if (qualityTier.isNotBlank()) summaryParts.add(qualityTier)
        if (bitDepth > 0) summaryParts.add("${bitDepth}-bit")
        if (sampleRate > 0) {
            summaryParts.add(if (sampleRate % 1000 == 0) "${sampleRate / 1000} kHz" else String.format(Locale.US, "%.1f kHz", sampleRate / 1000.0))
        }
        if (effectiveKbps > 0) summaryParts.add("$effectiveKbps kbps")

        val copyText = buildString {
            for (sec in sections) {
                append("=== ${sec.title} ===\n")
                for ((k, v) in sec.rows) {
                    append(String.format(Locale.US, "%-24s : %s\n", k, v))
                }
                append("\n")
            }
        }.trim()

        MediaInfoDetail(
            sections = sections,
            summaryBadge = summaryParts.joinToString(" · "),
            copyText = copyText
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

    private val thumbCache = LruCache<String, Bitmap>(120)
    private val noThumbIds = HashSet<String>()

    fun peekThumbnail(trackId: String): Bitmap? = thumbCache.get(trackId)

    suspend fun loadThumbnail(track: Track): Bitmap? = withContext(Dispatchers.IO) {
        thumbCache.get(track.id)?.let { return@withContext it }
        if (noThumbIds.contains(track.id)) return@withContext null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, track.uri)
            val bytes = retriever.embeddedPicture
            if (bytes == null || bytes.isEmpty()) {
                noThumbIds.add(track.id)
                return@withContext null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 160 && bounds.outHeight / sample > 160) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (bmp != null) thumbCache.put(track.id, bmp) else noThumbIds.add(track.id)
            bmp
        } catch (_: Exception) {
            noThumbIds.add(track.id)
            null
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }

    fun recordTrackPlay(trackId: String) {
        val count = prefs.getInt("play_cnt_$trackId", 0) + 1
        prefs.edit()
            .putInt("play_cnt_$trackId", count)
            .putLong("play_ts_$trackId", System.currentTimeMillis())
            .apply()
    }

    fun getPlayCount(trackId: String): Int = prefs.getInt("play_cnt_$trackId", 0)

    fun getLastPlayedAt(trackId: String): Long = prefs.getLong("play_ts_$trackId", 0L)

    fun getSavedLyrics(trackId: String): String? =
        context.getSharedPreferences("wusper_lyrics_store", Context.MODE_PRIVATE).getString(trackId, null)

    fun saveLyrics(trackId: String, raw: String) {
        context.getSharedPreferences("wusper_lyrics_store", Context.MODE_PRIVATE).edit()
            .putString(trackId, raw)
            .apply()
    }

    fun getBookmarks(trackId: String): MutableList<Pair<Long, String>> {
        val raw = prefs.getString("bm_$trackId", "[]") ?: "[]"
        val out = mutableListOf<Pair<Long, String>>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                out.add(obj.optLong("t", 0L) to obj.optString("l", "書籤"))
            }
        } catch (_: Exception) {}
        return out
    }

    fun saveBookmarks(trackId: String, items: List<Pair<Long, String>>) {
        val arr = JSONArray()
        for ((t, l) in items.sortedBy { it.first }) {
            val o = JSONObject()
            o.put("t", t)
            o.put("l", l)
            arr.put(o)
        }
        prefs.edit().putString("bm_$trackId", arr.toString()).apply()
    }
}
