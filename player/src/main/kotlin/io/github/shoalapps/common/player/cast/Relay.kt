package io.github.shoalapps.common.player.cast

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Part of a file: [total] is the whole file's size and [length] what [stream] holds, where they're known. */
class CastBytes(val stream: InputStream, val total: Long?, val length: Long?, val mimeType: String? = null)

/** A file that can be read from any place. [to] is the last byte wanted, or null for the rest. */
fun interface CastFile {
    @Throws(IOException::class)
    fun open(from: Long, to: Long?): CastBytes
}

/** A file on the web, asked for with [headers]. */
class WebFile(private val url: String, private val headers: Map<String, String> = emptyMap()) : CastFile {
    override fun open(from: Long, to: Long?): CastBytes {
        val web = Web.open(url, headers, from, to)
        val total = web.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
        val length = web.getHeaderField("Content-Length")?.toLongOrNull()
        // A server that doesn't do parts sends everything, so what comes before is thrown away.
        if (web.responseCode == 200 && from > 0) {
            val stream = web.inputStream
            var left = from
            val bin = ByteArray(16_384)
            while (left > 0) { val n = stream.read(bin, 0, minOf(left, bin.size.toLong()).toInt()); if (n < 0) throw IOException("Shorter than asked"); left -= n }
            return CastBytes(stream, length, length?.minus(from), web.contentType)
        }
        return CastBytes(web.inputStream, total ?: length.takeIf { from == 0L }, length, web.contentType)
    }
}

internal object Web {
    /** [from] 0 with no [to] asks for the whole thing in the ordinary way. */
    fun open(url: String, headers: Map<String, String>, from: Long = 0, to: Long? = null): HttpURLConnection {
        val web = URL(url).openConnection() as HttpURLConnection
        web.connectTimeout = 15_000
        web.readTimeout = 20_000
        headers.forEach { (k, v) -> web.setRequestProperty(k, v) }
        web.setRequestProperty("Accept-Encoding", "identity")
        if (from > 0 || to != null) web.setRequestProperty("Range", "bytes=$from-${to ?: ""}")
        if (web.responseCode !in 200..299) { val code = web.responseCode; web.disconnect(); throw Refused(code) }
        return web
    }

    class Refused(val code: Int) : IOException("The server answered $code")
}

/**
 * Lets the TV fetch from the phone what it can't fetch itself: videos whose server wants to be asked in a
 * certain way, files on the phone, and picture and sound that come apart. It answers only on the home
 * network, only for what was put here, and only to whoever knows the long random word in its address.
 */
internal class Relay(address: InetAddress) : java.io.Closeable {
    private val server = ServerSocket(0, 50, address)
    private val word = Crypto.random(16).hex()
    private val base = "http://${address.hostAddress!!.substringBefore('%').let { if (':' in it) "[$it]" else it }}:${server.localPort}/$word"
    private val workers = ThreadPoolExecutor(0, 32, 30, TimeUnit.SECONDS, SynchronousQueue()) { r -> Thread(r, "Relay").apply { isDaemon = true } }

    private sealed interface Page
    private class FilePage(val file: CastFile, val mimeType: String) : Page
    private class TextPage(val text: String, val mimeType: String) : Page
    private class WebPage(val url: String, val headers: Map<String, String>) : Page

    private val pages = HashMap<String, Page>()
    /** Playlists of live videos keep naming new pieces, so the oldest are forgotten. */
    private val pieces = object : LinkedHashMap<String, WebPage>(64, .75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, WebPage>) = size > 20_000
    }
    private val names = HashMap<String, String>()
    private var next = 0

    init {
        thread(name = "Relay door", isDaemon = true) {
            while (!server.isClosed) {
                val visitor = try { server.accept() } catch (_: IOException) { break }
                try { workers.execute { visitor.use(::serve) } } catch (_: java.util.concurrent.RejectedExecutionException) { visitor.close() }
            }
        }
    }

    fun file(file: CastFile, mimeType: String): String = put(FilePage(file, mimeType), ending(mimeType))

    /** An HLS playlist on the web. Everything it names is fetched through here too. */
    fun playlist(url: String, headers: Map<String, String>): String = put(WebPage(url, headers), ".m3u8")

    /** Picture and sound from two files, as one HLS video. */
    fun together(video: CastFile, audio: CastFile): String {
        val picture = FragmentedMp4.read(video)
        val sound = FragmentedMp4.read(audio)
        val pictureList = put(TextPage(picture.playlist(file(video, "video/mp4")), HLS), ".m3u8")
        val soundList = put(TextPage(sound.playlist(file(audio, "audio/mp4")), HLS), ".m3u8")
        val codecs = listOfNotNull(picture.codec, sound.codec).takeIf { it.size == 2 }?.joinToString(",")
        val main = "#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n" +
            "#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"sound\",NAME=\"Sound\",DEFAULT=YES,AUTOSELECT=YES,URI=\"$soundList\"\n" +
            "#EXT-X-STREAM-INF:BANDWIDTH=${picture.bitsPerSecond + sound.bitsPerSecond}${codecs?.let { ",CODECS=\"$it\"" }.orEmpty()}" +
            "${picture.size?.let { ",RESOLUTION=$it" }.orEmpty()},AUDIO=\"sound\"\n$pictureList\n"
        return put(TextPage(main, HLS), ".m3u8")
    }

    private fun put(page: Page, ending: String): String = synchronized(pages) { "${next++}$ending".also { pages[it] = page }.let { "$base/$it" } }

    /** The address here for a piece named in a playlist. */
    private fun piece(url: String, headers: Map<String, String>): String = synchronized(pages) {
        val name = names[url]?.takeIf { it in pieces } ?: run {
            val ending = Regex("""\.(m3u8|ts|m4s|mp4|m4a|aac|vtt|webvtt|key|cmfv|cmfa|mp3)$""").find(url.substringBefore('?').substringBefore('#').lowercase(Locale.ROOT))?.value.orEmpty()
            "p${next++}$ending".also { if (names.size > 40_000) names.clear(); names[url] = it }
        }
        pieces[name] = WebPage(url, headers)
        "$base/$name"
    }

    private fun serve(visitor: Socket) {
        try {
            visitor.soTimeout = 30_000
            val (first, headers, _) = AirPlayWire.readMessage(visitor.getInputStream().buffered())
            val out = visitor.getOutputStream().buffered(65_536)
            val (method, path) = first.split(' ').let { it[0] to it.getOrElse(1) { "" } }
            if (method == "OPTIONS") return out.head("204 No Content", emptyList())
            val name = path.substringBefore('?').removePrefix("/$word/")
            val page = if (path.startsWith("/$word/")) synchronized(pages) { pages[name] ?: pieces[name] } else null
            if (page == null || method != "GET" && method != "HEAD") return out.head("404 Not Found", listOf("Content-Length: 0"))
            val range = Regex("""bytes=(\d+)-(\d*)""").matchEntire(headers["range"].orEmpty().trim())
            val from = range?.groupValues?.get(1)?.toLongOrNull() ?: 0
            val to = range?.groupValues?.get(2)?.toLongOrNull()
            val body = method == "GET"
            try {
                when (page) {
                    is TextPage -> out.text(page.text, page.mimeType, body)
                    is FilePage -> out.part(page.file.open(from, to), page.mimeType, from, range != null, body)
                    is WebPage -> web(page, from, to, range != null, body, out)
                }
            } catch (e: Web.Refused) {
                out.head("${e.code} Refused", listOf("Content-Length: 0"))
            }
        } catch (_: Exception) { /* The TV hung up, as it does on every seek, or the video's server did. */ }
    }

    private fun web(page: WebPage, from: Long, to: Long?, ranged: Boolean, body: Boolean, out: OutputStream) {
        val web = Web.open(page.url, page.headers, from, to)
        try {
            val type = web.contentType.orEmpty()
            val input = web.inputStream.buffered()
            input.mark(16)
            val start = ByteArray(7).also { var n = 0; while (n < 7) { val r = input.read(it, n, 7 - n); if (r < 0) break; n += r } }
            input.reset()
            if (String(start, Charsets.US_ASCII) == "#EXTM3U") {
                val text = input.readBytes().toString(Charsets.UTF_8)
                out.text(rewrite(text, web.url.toString()) { piece(it, page.headers) }, HLS, body)
            } else {
                val partial = web.responseCode == 206
                val length = web.getHeaderField("Content-Length")?.toLongOrNull()
                val total = web.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                out.part(CastBytes(input, total, length), type.ifEmpty { "application/octet-stream" }, from, ranged && partial, body)
            }
        } finally { web.disconnect() }
    }

    private fun OutputStream.text(text: String, type: String, body: Boolean) {
        val bytes = text.toByteArray()
        head("200 OK", listOf("Content-Type: $type", "Content-Length: ${bytes.size}", "Cache-Control: no-store"))
        if (body) { write(bytes); flush() }
    }

    private fun OutputStream.part(bytes: CastBytes, type: String, from: Long, partial: Boolean, body: Boolean) = bytes.stream.use { stream ->
        val fields = mutableListOf("Content-Type: $type", "Accept-Ranges: bytes")
        bytes.length?.let { fields += "Content-Length: $it" }
        val length = bytes.length
        if (partial && length != null) {
            fields += "Content-Range: bytes $from-${from + length - 1}/${bytes.total ?: "*"}"
            head("206 Partial Content", fields)
        } else head("200 OK", fields)
        if (body) {
            // A file on the phone goes on past the part that was asked for.
            var left = length ?: Long.MAX_VALUE
            val bin = ByteArray(65_536)
            while (left > 0) { val n = stream.read(bin, 0, minOf(left, bin.size.toLong()).toInt()); if (n < 0) break; write(bin, 0, n); left -= n }
            flush()
        }
    }

    private fun OutputStream.head(status: String, fields: List<String>) {
        // A Chromecast's player is a web page, and may only read what says any page may.
        val all = listOf("HTTP/1.1 $status") + fields + listOf(
            "Access-Control-Allow-Origin: *", "Access-Control-Allow-Headers: Content-Type, Accept-Encoding, Range",
            "Access-Control-Expose-Headers: Content-Length, Content-Range", "Connection: close",
        )
        write((all.joinToString("\r\n") + "\r\n\r\n").toByteArray())
        flush()
    }

    override fun close() {
        runCatching { server.close() }
        workers.shutdownNow()
    }

    companion object {
        const val HLS = "application/vnd.apple.mpegurl"
        private val NAMED = Regex("URI=\"([^\"]+)\"")

        private fun ending(type: String) = when (type.lowercase(Locale.ROOT)) { "video/mp4" -> ".mp4"; "audio/mp4" -> ".m4a"; "audio/mpeg" -> ".mp3"; "video/webm" -> ".webm"; else -> "" }

        /** The playlist [text] from [base], with every address in it put through [address]. */
        fun rewrite(text: String, base: String, address: (String) -> String): String {
            fun here(name: String): String {
                if (name.startsWith("data:")) return name
                val full = runCatching { URI(base).resolve(name).toString() }.getOrElse { URL(URL(base), name).toString() }
                // Only the web: a playlist mustn't be able to name anything on the phone. Other schemes (skd:) are left alone.
                return if (full.startsWith("http://") || full.startsWith("https://")) address(full) else name
            }
            return text.lineSequence().joinToString("\n") { line ->
                val bare = line.trim()
                when {
                    bare.isEmpty() -> bare
                    bare.startsWith("#") -> NAMED.replace(bare) { "URI=\"${here(it.groupValues[1])}\"" }
                    else -> here(bare)
                }
            }
        }
    }
}
