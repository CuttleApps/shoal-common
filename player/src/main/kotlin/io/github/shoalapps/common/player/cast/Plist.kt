package io.github.shoalapps.common.player.cast

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Apple's property lists, as far as AirPlay needs them: maps with text keys, lists, text, whole and
 * broken numbers, booleans and bytes. Written in the binary form, read in the binary or XML form.
 */
internal object Plist {
    private val MAGIC = "bplist00".toByteArray()
    private const val DEEPEST = 32

    fun write(root: Any): ByteArray {
        val objects = mutableListOf<Any>()
        val children = HashMap<Int, IntArray>()
        fun add(value: Any): Int {
            val at = objects.size
            objects += value
            when (value) {
                is Map<*, *> -> children[at] = (value.keys.map { add(it as String) } + value.values.map { add(it!!) }).toIntArray()
                is List<*> -> children[at] = value.map { add(it!!) }.toIntArray()
            }
            return at
        }
        add(root)
        val refSize = if (objects.size < 256) 1 else 2
        val out = ByteArrayOutputStream()
        out.write(MAGIC)
        val offsets = objects.mapIndexed { i, value ->
            val offset = out.size()
            when (value) {
                is Boolean -> out.write(if (value) 0x09 else 0x08)
                is Int, is Long -> out.int((value as Number).toLong())
                is Float, is Double -> { out.write(0x23); out.big(java.lang.Double.doubleToLongBits((value as Number).toDouble()), 8) }
                is ByteArray -> { out.marker(0x40, value.size); out.write(value) }
                is String -> if (value.all { it.code < 128 }) { out.marker(0x50, value.length); out.write(value.toByteArray(Charsets.US_ASCII)) }
                    else { out.marker(0x60, value.length); out.write(value.toByteArray(Charsets.UTF_16BE)) }
                is Map<*, *> -> { out.marker(0xD0, value.size); children.getValue(i).forEach { out.big(it.toLong(), refSize) } }
                is List<*> -> { out.marker(0xA0, value.size); children.getValue(i).forEach { out.big(it.toLong(), refSize) } }
                else -> throw IllegalArgumentException("Not for a property list: ${value.javaClass}")
            }
            offset
        }
        val table = out.size()
        offsets.forEach { out.big(it.toLong(), 4) }
        out.write(ByteArray(6)); out.write(4); out.write(refSize)
        out.big(objects.size.toLong(), 8); out.big(0, 8); out.big(table.toLong(), 8)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.big(value: Long, size: Int) { for (i in size - 1 downTo 0) write((value ushr (8 * i)).toInt() and 0xFF) }
    private fun ByteArrayOutputStream.int(value: Long) = when (value) {
        in 0..0xFF -> { write(0x10); big(value, 1) }
        in 0..0xFFFF -> { write(0x11); big(value, 2) }
        in 0..0xFFFFFFFFL -> { write(0x12); big(value, 4) }
        else -> { write(0x13); big(value, 8) }
    }
    private fun ByteArrayOutputStream.marker(kind: Int, size: Int) {
        if (size < 15) write(kind or size) else { write(kind or 15); int(size.toLong()) }
    }

    /** A map of what's in [bytes], or an empty one if it isn't a property list with a map on top. */
    fun readMap(bytes: ByteArray): Map<String, Any?> = runCatching {
        val value = if (bytes.size > 40 && bytes.copyOf(8).contentEquals(MAGIC)) binary(bytes) else xml(bytes)
        @Suppress("UNCHECKED_CAST") (value as? Map<String, Any?>)
    }.getOrNull().orEmpty()

    private fun binary(b: ByteArray): Any? {
        val end = b.size - 32
        fun big(at: Int, size: Int): Long { var v = 0L; for (i in 0 until size) v = (v shl 8) or (b[at + i].toLong() and 0xFF); return v }
        val offsetSize = b[end + 6].toInt()
        val refSize = b[end + 7].toInt()
        val table = big(end + 24, 8).toInt()
        // What comes from the network can point at itself, so there's a limit to how much is read.
        var left = 10_000
        fun read(index: Int, depth: Int): Any? {
            if (depth > DEEPEST || left-- <= 0) throw IOException("Property list too deep")
            var at = big(table + index * offsetSize, offsetSize).toInt()
            val marker = b[at++].toInt() and 0xFF
            val low = marker and 0x0F
            fun size(): Int = if (low < 15) low else { val bytes = 1 shl (b[at].toInt() and 0x0F); at++; big(at, bytes).toInt().also { at += bytes } }
            return when (marker shr 4) {
                0x0 -> when (marker) { 0x08 -> false; 0x09 -> true; else -> null }
                0x1 -> if (low == 4) big(at + 8, 8) else big(at, 1 shl low)
                0x2, 0x3 -> if (low == 2) Float.fromBits(big(at, 4).toInt()).toDouble() else Double.fromBits(big(at, 8))
                0x4 -> { val n = size(); b.copyOfRange(at, at + n) }
                0x5 -> { val n = size(); String(b, at, n, Charsets.US_ASCII) }
                0x6 -> { val n = size(); String(b, at, n * 2, Charsets.UTF_16BE) }
                0x8 -> big(at, low + 1)
                0xA, 0xC -> { val n = size(); List(n) { read(big(at + it * refSize, refSize).toInt(), depth + 1) } }
                0xD -> {
                    val n = size()
                    (0 until n).associate {
                        read(big(at + it * refSize, refSize).toInt(), depth + 1).toString() to read(big(at + (n + it) * refSize, refSize).toInt(), depth + 1)
                    }
                }
                else -> null
            }
        }
        return read(big(end + 16, 8).toInt(), 0)
    }

    private val TAG = Regex("""<(/?)(dict|array|key|string|integer|real|true|false|data|date)\s*(/?)>([^<]*)""")

    /** Enough XML for a receiver's answer. No library, so no outside entities to worry about. */
    private fun xml(bytes: ByteArray): Any? {
        val tags = TAG.findAll(String(bytes, Charsets.UTF_8)).toList()
        var at = 0
        fun text(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
        fun value(depth: Int): Any? {
            if (depth > DEEPEST) throw IOException("Property list too deep")
            val (_, name, empty, inside) = tags[at++].destructured
            fun close() { if (empty.isEmpty()) at++ }
            return when (name) {
                "dict" -> buildMap {
                    if (empty.isNotEmpty()) return@buildMap
                    while (tags[at].groupValues[1].isEmpty()) { val key = text(tags[at].groupValues[4]); at += 2; put(key, value(depth + 1)) }
                    at++
                }
                "array" -> buildList {
                    if (empty.isNotEmpty()) return@buildList
                    while (tags[at].groupValues[1].isEmpty()) add(value(depth + 1))
                    at++
                }
                "true", "false" -> { close(); name == "true" }
                "integer" -> { close(); inside.trim().toLongOrNull() }
                "real" -> { close(); inside.trim().toDoubleOrNull() }
                else -> { close(); text(inside) }
            }
        }
        return value(0)
    }
}
