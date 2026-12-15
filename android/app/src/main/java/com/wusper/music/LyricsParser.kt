package com.wusper.music

import android.content.Context
import android.net.Uri
import java.nio.charset.StandardCharsets

data class LyricLine(
    val timeMs: Long, // -1L for unsynced plain text
    val text: String
)

object LyricsParser {

    private val timeRegex = Regex("""\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?]""")

    fun parse(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val timed = mutableListOf<LyricLine>()
        val plain = mutableListOf<LyricLine>()

        for (rawLine in raw.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val matches = timeRegex.findAll(line).toList()
            if (matches.isNotEmpty()) {
                val lyricText = line.replace(timeRegex, "").trim()
                if (lyricText.isEmpty()) continue
                for (m in matches) {
                    val min = m.groupValues[1].toLongOrNull() ?: 0L
                    val sec = m.groupValues[2].toLongOrNull() ?: 0L
                    val fracStr = m.groupValues[3]
                    val ms = when (fracStr.length) {
                        1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                        2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                        3 -> fracStr.toLongOrNull() ?: 0L
                        else -> 0L
                    }
                    timed.add(LyricLine(min * 60_000L + sec * 1000L + ms, lyricText))
                }
            } else if (!line.startsWith("[") || !line.endsWith("]")) {
                plain.add(LyricLine(-1L, line))
            }
        }
        return if (timed.isNotEmpty()) timed.sortedBy { it.timeMs } else plain
    }

    fun activeLineIndex(lines: List<LyricLine>, positionMs: Long): Int {
        if (lines.isEmpty() || lines.first().timeMs < 0L) return -1
        var active = -1
        for (i in lines.indices) {
            if (lines[i].timeMs <= positionMs + 150L) active = i else break
        }
        return active
    }

    fun extractEmbeddedLyrics(context: Context, uri: Uri): String? {
        val buf = ByteArray(131072) // Scan first 128 KB for FLAC Vorbis Comment or ID3v2 USLT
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
        if (n < 16) return null

        val head4 = String(buf, 0, 4, StandardCharsets.ISO_8859_1)

        // 1. FLAC VORBIS_COMMENT (LYRICS / UNSYNCEDLYRICS)
        if (head4 == "fLaC") {
            var pos = 4
            while (pos + 4 <= n) {
                val hdr = buf[pos].toInt() and 0xFF
                val isLast = (hdr and 0x80) != 0
                val blockType = hdr and 0x7F
                val blockLen = ((buf[pos + 1].toInt() and 0xFF) shl 16) or
                    ((buf[pos + 2].toInt() and 0xFF) shl 8) or
                    (buf[pos + 3].toInt() and 0xFF)
                pos += 4
                if (pos + blockLen > n) break
                if (blockType == 4 && blockLen >= 8) {
                    var vp = pos
                    val vLen = readLE32(buf, vp)
                    vp += 4 + vLen
                    if (vp + 4 <= pos + blockLen) {
                        val cnt = readLE32(buf, vp).coerceIn(0, 128)
                        vp += 4
                        for (i in 0 until cnt) {
                            if (vp + 4 > pos + blockLen) break
                            val cLen = readLE32(buf, vp)
                            vp += 4
                            if (cLen <= 0 || vp + cLen > pos + blockLen) break
                            val entry = String(buf, vp, cLen, StandardCharsets.UTF_8)
                            vp += cLen
                            val eq = entry.indexOf('=')
                            if (eq > 0) {
                                val k = entry.substring(0, eq).uppercase()
                                if (k == "LYRICS" || k == "UNSYNCEDLYRICS" || k == "UNSYNCED LYRICS") {
                                    val v = entry.substring(eq + 1).trim()
                                    if (v.isNotBlank()) return v
                                }
                            }
                        }
                    }
                }
                pos += blockLen
                if (isLast) break
            }
        }

        // 2. ID3v2 USLT frame
        if (head4.startsWith("ID3") && n >= 20) {
            val major = buf[3].toInt() and 0xFF
            var pos = 10
            while (pos + 10 < n) {
                val fid = String(buf, pos, 4, StandardCharsets.ISO_8859_1)
                if (fid[0] == '\u0000') break
                val fSize = if (major == 4) {
                    ((buf[pos + 4].toInt() and 0x7F) shl 21) or
                        ((buf[pos + 5].toInt() and 0x7F) shl 14) or
                        ((buf[pos + 6].toInt() and 0x7F) shl 7) or
                        (buf[pos + 7].toInt() and 0x7F)
                } else {
                    ((buf[pos + 4].toInt() and 0xFF) shl 24) or
                        ((buf[pos + 5].toInt() and 0xFF) shl 16) or
                        ((buf[pos + 6].toInt() and 0xFF) shl 8) or
                        (buf[pos + 7].toInt() and 0xFF)
                }
                pos += 10
                if (fSize <= 0 || pos + fSize > n) break
                if (fid == "USLT" && fSize > 5) {
                    val enc = buf[pos].toInt() and 0xFF
                    // Skip encoding (1) + language (3) + content descriptor (null-terminated)
                    var p = pos + 4
                    val end = pos + fSize
                    val text = when (enc) {
                        1, 2 -> {
                            while (p + 1 < end && !(buf[p].toInt() == 0 && buf[p + 1].toInt() == 0)) p += 2
                            p += 2
                            if (p < end) String(buf, p, end - p, if (enc == 1) StandardCharsets.UTF_16 else StandardCharsets.UTF_16BE) else ""
                        }
                        3 -> {
                            while (p < end && buf[p].toInt() != 0) p++
                            p++
                            if (p < end) String(buf, p, end - p, StandardCharsets.UTF_8) else ""
                        }
                        else -> {
                            while (p < end && buf[p].toInt() != 0) p++
                            p++
                            if (p < end) String(buf, p, end - p, StandardCharsets.ISO_8859_1) else ""
                        }
                    }.trim()
                    if (text.isNotBlank()) return text
                }
                pos += fSize
            }
        }
        return null
    }

    private fun readLE32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
}
