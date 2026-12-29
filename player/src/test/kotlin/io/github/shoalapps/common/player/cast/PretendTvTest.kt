package io.github.shoalapps.common.player.cast

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Plays to a pretend Apple TV and a pretend Chromecast (ci/pretend_tvs.py), which open the video with
 * FFmpeg. Only runs where PRETEND_TVS names a Python that has pyatv and pychromecast.
 */
class PretendTvTest {
    private lateinit var tvs: Process
    private val told = CopyOnWriteArrayList<JSONObject>()
    private val statuses = CopyOnWriteArrayList<TvStatus>()
    private lateinit var picture: File
    private lateinit var sound: File
    private val listener = object : TvListener {
        override fun status(status: TvStatus) { statuses += status }
        override fun lost() { statuses += TvStatus(TvState.FAILED) }
    }

    @Before fun start() {
        val python = System.getenv("PRETEND_TVS")
        assumeTrue("PRETEND_TVS isn't set", !python.isNullOrBlank())
        val script = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "ci/pretend_tvs.py") }.first { it.exists() }
        tvs = ProcessBuilder(python, script.path).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        thread(isDaemon = true) { tvs.inputStream.bufferedReader().forEachLine { println(it); told += JSONObject(it) } }
        picture = make("video.mp4", "-f", "lavfi", "-i", "testsrc=s=320x180:r=25:d=8", "-c:v", "libx264", "-g", "50", "-pix_fmt", "yuv420p")
        sound = make("audio.m4a", "-f", "lavfi", "-i", "sine=d=8", "-c:a", "aac")
    }

    /** A file like YouTube's: in pieces, with one index at the start. */
    private fun make(name: String, vararg how: String): File {
        val file = File.createTempFile("cast", name).apply { deleteOnExit() }
        val made = ProcessBuilder(listOf("ffmpeg", "-v", "error", "-y") + how + listOf("-movflags", "+frag_keyframe+empty_moov+default_base_moof+global_sidx", "-frag_duration", "2000000", "-f", "mp4", file.path)).inheritIO().start()
        assertEquals(0, made.waitFor())
        return file
    }

    @After fun stop() { if (::tvs.isInitialized) tvs.destroy() }

    private fun <T> until(what: String, seconds: Int = 30, find: () -> T?): T {
        repeat(seconds * 20) { if (!tvs.isAlive) throw AssertionError("The pretend TVs stopped"); find()?.let { return it }; Thread.sleep(50) }
        throw AssertionError("Never: $what. Told $told, saw $statuses")
    }
    private fun did(tv: String, what: String) = until("$tv $what") { told.firstOrNull { it.optString("tv") == tv && it.optString("did") == what } }
    private fun port(tv: String) = until("$tv open") { told.firstOrNull { it.optString("tv") == tv && it.has("port") } }.getInt("port")
    private fun sees(state: TvState) = until("$state") { statuses.lastOrNull()?.takeIf { it.state == state } }

    private fun File.served() = CastFile { from, to ->
        val file = RandomAccessFile(this, "r").apply { seek(from) }
        val length = minOf(to?.plus(1) ?: file.length(), file.length()) - from
        val bytes = ByteArray(length.toInt()).also(file::readFully)
        file.close()
        CastBytes(bytes.inputStream(), this.length(), length)
    }

    @Test fun appleTv() {
        val port = port("apple")
        val features = AirPlayFeatures(mapOf("features" to "0x4A7FDFD5,0xBC157FDE", "flags" to "0x208"))
        assertTrue(features.second && features.playsVideo && features.wantsCode)
        try { AirPlay(HOST, port, features, null, "Phone", listener).close(); throw AssertionError("No code asked for") } catch (_: CodeNeeded) { }
        try { AirPlayPairing(HOST, port).use { it.finish("1111") }; throw AssertionError("Wrong code taken") } catch (_: PairingRefused) { }
        val keys = AirPlayPairing(HOST, port).use { did("apple", "shows code"); it.finish("2271") }
        did("apple", "paired")
        assertEquals(keys, PairedKeys.load(keys.save()))
        val tv = AirPlay(HOST, port, features, PairedKeys.load(keys.save()), "Phone", listener)
        did("apple", "verified")
        plays("apple", tv)
        assertEquals(1.0, did("apple", "rate").getDouble("rate"), 0.0)
        did("apple", "time").run { assertEquals(0xD3, getInt("kind")); assertTrue(getBoolean("echoed")); assertTrue(getBoolean("right")) }
        assertEquals("7", did("apple", "event answered").getString("cseq"))
    }

    @Test fun televisionThatAsksForNoCode() {
        val features = AirPlayFeatures(mapOf("features" to "0x7F8AD0,0x10BCF46"))
        val tv = AirPlay(HOST, port("apple"), features, null, "Phone", listener)
        tv.load(item(Relay(tv.phone).together(picture.served(), sound.served()), 0))
        sees(TvState.PLAYING)
        tv.close()
        did("apple", "stop")
    }

    @Test fun chromecast() {
        val tv = GoogleCast(HOST, port("chromecast"), listener)
        plays("chromecast", tv)
        assertEquals("fmp4", did("chromecast", "play").getString("pieces"))
        did("chromecast", "pong")
        assertFalse(told.any { it.optString("did") in listOf("spoken to too early", "broke") })
    }

    private fun item(url: String, startMs: Long) = TvItem(url, Relay.HLS, "A \"title\" with ünïcode", null, null, startMs, live = false, mp4Pieces = true)

    private fun plays(name: String, tv: TvSession) {
        val relay = Relay(tv.phone)
        tv.load(item(relay.together(picture.served(), sound.served()), 1_000))
        val play = did(name, "play")
        assertEquals("", play.getString("error"))
        assertEquals("[\"aac\",\"h264\"]", play.getJSONArray("codecs").toString())
        assertEquals(1.0, play.getDouble("start"), 0.01)
        assertEquals(8_000, sees(TvState.PLAYING).durationMs)
        tv.pause(); sees(TvState.PAUSED)
        tv.seekTo(6_000); tv.play()
        assertTrue(sees(TvState.PLAYING).positionMs >= 6_000)
        sees(TvState.ENDED)
        tv.close()
        did(name, "stop")
        relay.close()
        assertFalse(statuses.any { it.state == TvState.FAILED })
    }

    @Test fun relayKeepsToItself() {
        assumeTrue(::picture.isInitialized)
        val relay = Relay(InetAddress.getByName(HOST))
        val url = relay.file(picture.served(), "video/mp4")
        val whole = java.net.URL(url).openConnection().getInputStream().readBytes()
        assertArrayEquals(picture.readBytes(), whole)
        val part = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply { setRequestProperty("Range", "bytes=10-19") }
        assertEquals(206, part.responseCode)
        assertEquals("bytes 10-19/${picture.length()}", part.getHeaderField("Content-Range"))
        assertArrayEquals(whole.copyOfRange(10, 20), part.inputStream.readBytes())
        val guess = java.net.URL(url.replace(Regex("/[0-9a-f]{32}/"), "/${"0".repeat(32)}/")).openConnection() as java.net.HttpURLConnection
        assertEquals(404, guess.responseCode)
        relay.close()
    }

    @Test fun webPlaylists() {
        val folder = File(picture.parentFile, "hls${System.nanoTime()}").apply { mkdirs() }
        assertEquals(0, ProcessBuilder("ffmpeg", "-v", "error", "-i", picture.path, "-i", sound.path, "-c", "copy", "-f", "hls", "-hls_time", "2", "-hls_list_size", "0", "-master_pl_name", "main.m3u8", "${folder.path}/v.m3u8").inheritIO().start().waitFor())
        val asked = CopyOnWriteArrayList<String?>()
        val web = java.net.ServerSocket(0, 50, InetAddress.getByName(HOST))
        thread(isDaemon = true) {
            while (!web.isClosed) runCatching {
                web.accept().use { visitor ->
                    val (first, headers, _) = AirPlayWire.readMessage(visitor.getInputStream())
                    asked += headers["referer"]
                    val file = File(folder, first.split(' ')[1])
                    val body = if (file.isFile) file.readBytes() else ByteArray(0)
                    visitor.getOutputStream().write("HTTP/1.1 ${if (file.isFile) 200 else 404} OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray() + body)
                }
            }
        }
        val tv = GoogleCast(HOST, port("chromecast"), listener)
        val relay = Relay(tv.phone)
        tv.load(item(relay.playlist("http://$HOST:${web.localPort}/main.m3u8", mapOf("Referer" to "https://example.com/")), 0))
        val play = did("chromecast", "play")
        assertEquals("", play.getString("error"))
        assertEquals("[\"aac\",\"h264\"]", play.getJSONArray("codecs").toString())
        assertTrue(asked.size > 4 && asked.all { it == "https://example.com/" })
        tv.close(); relay.close(); web.close()
    }

    private companion object { const val HOST = "127.0.0.1" }
}
