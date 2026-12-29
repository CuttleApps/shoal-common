package io.github.shoalapps.common.player.cast

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * What's inside an MP4 file made of pieces, as YouTube's are: where its opening part ends and where each
 * piece is. That's all an HLS playlist needs, so nothing has to be converted.
 */
internal class FragmentedMp4(private val opening: Long, private val pieces: List<Piece>, val codec: String?, val size: String?) {
    class Piece(val from: Long, val bytes: Long, val seconds: Double)

    val bitsPerSecond: Long get() = pieces.maxOf { if (it.seconds > 0) (it.bytes * 8 / it.seconds).toLong() else 0 }.coerceAtLeast(1)

    fun playlist(address: String): String = buildString {
        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-TARGETDURATION:${Math.ceil(pieces.maxOf { it.seconds }).toInt().coerceAtLeast(1)}\n")
        append("#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXT-X-INDEPENDENT-SEGMENTS\n")
        append("#EXT-X-MAP:URI=\"$address\",BYTERANGE=\"$opening@0\"\n")
        pieces.forEach { append("#EXTINF:%.5f,\n#EXT-X-BYTERANGE:${it.bytes}@${it.from}\n$address\n".format(java.util.Locale.ROOT, it.seconds)) }
        append("#EXT-X-ENDLIST\n")
    }

    companion object {
        /** An index is never this long. Without a limit, a wrong file would be read to its end. */
        private const val MOST = 8 shl 20

        fun read(file: CastFile): FragmentedMp4 {
            var have = ByteArray(0)
            fun need(size: Long) {
                if (size <= have.size) return
                if (size > MOST) throw IOException("No index near the start")
                val upTo = maxOf(size, have.size + 131_072L)
                val more = ByteArrayOutputStream()
                file.open(have.size.toLong(), upTo - 1).stream.use { input ->
                    val part = ByteArray(16_384)
                    while (have.size + more.size() < upTo) { val n = input.read(part); if (n < 0) break; more.write(part, 0, n) }
                }
                have += more.toByteArray()
                if (have.size < size) throw IOException("File cut short")
            }
            fun big(at: Int, n: Int): Long { var v = 0L; for (i in 0 until n) v = v shl 8 or (have[at + i].toLong() and 0xFF); return v }

            var at = 0L
            var moov: IntRange? = null
            while (true) {
                need(at + 16)
                val here = at.toInt()
                val size = big(here, 4).let { if (it == 1L) big(here + 8, 8) else it }
                val kind = String(have, here + 4, 4, Charsets.ISO_8859_1)
                if (size < 8) throw IOException("Not an MP4 file made of pieces")
                when (kind) {
                    "moov" -> { need(at + size); moov = here until (at + size).toInt() }
                    "moof", "mdat" -> throw IOException("No index before the video")
                    "sidx" -> {
                        need(at + size)
                        val open = moov ?: throw IOException("No opening part")
                        val wide = have[here + 8].toInt() != 0
                        val scale = big(here + 16, 4)
                        var p = here + 20 + if (wide) 8 else 4
                        var from = at + size + big(p, if (wide) 8 else 4)
                        p += if (wide) 8 else 4
                        val count = big(p + 2, 2).toInt()
                        p += 4
                        if (scale <= 0 || count == 0 || p + count * 12L > at + size) throw IOException("Its index is broken")
                        val pieces = List(count) {
                            val first = big(p, 4)
                            if (first ushr 31 == 1L) throw IOException("Its index only names more indexes")
                            Piece(from, first, big(p + 4, 4).toDouble() / scale).also { piece -> from += piece.bytes; p += 12 }
                        }
                        return FragmentedMp4(at, pieces, codecIn(have, open), sizeIn(have, open))
                    }
                }
                at += size
            }
        }

        private fun find(bytes: ByteArray, within: IntRange, name: String): Int {
            val wanted = name.toByteArray(Charsets.US_ASCII)
            return within.firstOrNull { i -> i + 80 < bytes.size && wanted.indices.all { bytes[i + it] == wanted[it] } } ?: -1
        }

        private fun codecIn(bytes: ByteArray, moov: IntRange): String? {
            val avc = find(bytes, moov, "avcC")
            if (avc > 0) return "avc1." + bytes.copyOfRange(avc + 5, avc + 8).hex()
            return if (find(bytes, moov, "mp4a") > 0) "mp4a.40.2" else null
        }

        private fun sizeIn(bytes: ByteArray, moov: IntRange): String? {
            val at = find(bytes, moov, "avc1").takeIf { it > 0 } ?: return null
            fun two(i: Int) = (bytes[i].toInt() and 0xFF shl 8) or (bytes[i + 1].toInt() and 0xFF)
            return "${two(at + 28)}x${two(at + 30)}"
        }
    }
}
