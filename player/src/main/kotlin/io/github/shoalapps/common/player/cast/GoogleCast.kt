package io.github.shoalapps.common.player.cast

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

/** One message of Google Cast's protocol: a few fields of a protocol buffer around some JSON. */
internal data class CastMessage(val source: String, val destination: String, val namespace: String, val payload: String) {
    fun bytes(): ByteArray = ByteArrayOutputStream().apply {
        write(0x08); write(0) // Version 1.0
        text(2, source); text(3, destination); text(4, namespace)
        write(0x28); write(0) // Text, not bytes
        text(6, payload)
    }.toByteArray()

    private fun ByteArrayOutputStream.text(field: Int, value: String) {
        val bytes = value.toByteArray()
        write(field shl 3 or 2)
        var n = bytes.size
        while (n > 0x7F) { write(n and 0x7F or 0x80); n = n ushr 7 }
        write(n)
        write(bytes)
    }

    companion object {
        fun read(bytes: ByteArray): CastMessage {
            var at = 0
            fun number(): Long {
                var value = 0L
                var shift = 0
                while (true) {
                    if (at >= bytes.size || shift > 63) throw IOException("Cast message cut short")
                    val b = bytes[at++].toInt()
                    value = value or ((b and 0x7F).toLong() shl shift)
                    if (b and 0x80 == 0) return value
                    shift += 7
                }
            }
            val texts = HashMap<Int, String>()
            while (at < bytes.size) {
                val tag = number().toInt()
                when (tag and 7) {
                    0 -> number()
                    2 -> {
                        val n = number()
                        if (n < 0 || n > bytes.size - at) throw IOException("Cast message cut short")
                        texts[tag ushr 3] = String(bytes, at, n.toInt()); at += n.toInt()
                    }
                    1 -> at += 8
                    5 -> at += 4
                    else -> throw IOException("Not a Cast message")
                }
            }
            return CastMessage(texts[2].orEmpty(), texts[3].orEmpty(), texts[4].orEmpty(), texts[6].orEmpty())
        }
    }
}

/** Plays on a Chromecast, or a TV with Google Cast built in, through the player every one of them has. */
internal class GoogleCast(host: String, port: Int, private val listener: TvListener) : TvSession {
    private val socket: Socket = connect(host, port)
    private val input = DataInputStream(socket.getInputStream().buffered())
    private val output = socket.getOutputStream()
    private val requests = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<Int, LinkedBlockingQueue<JSONObject>>()
    @Volatile private var closed = false
    @Volatile private var app = ""
    @Volatile private var appSession = ""
    @Volatile private var media = 0
    @Volatile private var duration = 0L
    @Volatile private var loading = false

    override val phone: java.net.InetAddress get() = socket.localAddress
    override val changesSpeed get() = true
    override val changesVolume get() = true

    init {
        try {
            send(RECEIVER, CONNECTION, JSONObject().put("type", "CONNECT"))
            thread(name = "Cast reading", isDaemon = true) { read() }
            thread(name = "Cast heartbeat", isDaemon = true) { beat() }
            val status = ask(RECEIVER, RECEIVING, JSONObject().put("type", "LAUNCH").put("appId", PLAYER), 20)
            if (status.optString("type") == "LAUNCH_ERROR") throw IOException("The TV couldn't open its player: ${status.optString("reason")}")
            // The first answer can come before the player is up.
            var tries = 0
            var found = playerIn(status)
            while (found == null && tries++ < 20) {
                Thread.sleep(500)
                found = playerIn(ask(RECEIVER, RECEIVING, JSONObject().put("type", "GET_STATUS")))
            }
            found ?: throw IOException("The TV didn't open its player")
            app = found.getString("transportId")
            appSession = found.getString("sessionId")
            send(app, CONNECTION, JSONObject().put("type", "CONNECT"))
        } catch (e: Exception) {
            closed = true
            runCatching { socket.close() }
            throw e as? IOException ?: IOException(e)
        }
    }

    private fun playerIn(answer: JSONObject): JSONObject? {
        val apps = answer.optJSONObject("status")?.optJSONArray("applications") ?: return null
        return (0 until apps.length()).map(apps::getJSONObject).firstOrNull { it.optString("appId") == PLAYER && it.has("transportId") }
    }

    override fun load(item: TvItem) {
        val about = JSONObject().put("metadataType", 0).put("title", item.title)
        item.subtitle?.let { about.put("subtitle", it) }
        item.artwork?.let { about.put("images", JSONArray().put(JSONObject().put("url", it))) }
        val what = JSONObject().put("contentId", item.url).put("contentType", item.mimeType)
            .put("streamType", if (item.live) "LIVE" else "BUFFERED").put("metadata", about)
        if (item.mp4Pieces) what.put("hlsSegmentFormat", "fmp4").put("hlsVideoSegmentFormat", "fmp4")
        loading = true
        duration = 0
        listener.status(TvStatus(TvState.LOADING, item.startMs))
        val request = JSONObject().put("type", "LOAD").put("sessionId", appSession).put("media", what).put("autoplay", true)
        if (!item.live) request.put("currentTime", item.startMs / 1000.0)
        val answer = try { ask(app, MEDIA, request, 30) } finally { loading = false }
        if (answer.optString("type") != "MEDIA_STATUS") { listener.status(TvStatus(TvState.FAILED)); return }
        report(answer)
    }

    override fun play() = control("PLAY")
    override fun pause() = control("PAUSE")
    override fun seekTo(ms: Long) = control("SEEK") { put("currentTime", ms / 1000.0) }
    override fun speed(speed: Float) = control("SET_PLAYBACK_RATE") { put("playbackRate", speed.toDouble()) }
    override fun volume(level: Float) = send(RECEIVER, RECEIVING, JSONObject().put("type", "SET_VOLUME").put("requestId", requests.getAndIncrement())
        .put("volume", JSONObject().put("level", level.coerceIn(0f, 1f).toDouble())))

    private fun control(type: String, more: JSONObject.() -> Unit = {}) {
        if (media != 0) send(app, MEDIA, JSONObject().put("type", type).put("mediaSessionId", media).put("requestId", requests.getAndIncrement()).apply(more))
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching {
            send(RECEIVER, RECEIVING, JSONObject().put("type", "STOP").put("sessionId", appSession).put("requestId", requests.getAndIncrement()))
            send(RECEIVER, CONNECTION, JSONObject().put("type", "CLOSE"))
        }
        runCatching { socket.close() }
    }

    private fun send(to: String, namespace: String, what: JSONObject) {
        val bytes = CastMessage(ME, to, namespace, what.toString()).bytes()
        synchronized(output) {
            output.write(ByteArray(4) { (bytes.size ushr (24 - 8 * it)).toByte() } + bytes)
            output.flush()
        }
    }

    private fun ask(to: String, namespace: String, what: JSONObject, seconds: Long = 10): JSONObject {
        val id = requests.getAndIncrement()
        val answers = LinkedBlockingQueue<JSONObject>()
        waiting[id] = answers
        try {
            send(to, namespace, what.put("requestId", id))
            val answer = answers.poll(seconds, TimeUnit.SECONDS) ?: throw IOException("The TV didn't answer")
            if (answer.optString("type") == GONE) throw IOException("The TV went away")
            return answer
        } finally { waiting.remove(id) }
    }

    private fun read() {
        try {
            while (true) {
                val size = input.readInt()
                if (size !in 1..MOST) throw IOException("Not a Cast message")
                val message = CastMessage.read(ByteArray(size).also(input::readFully))
                val json = runCatching { JSONObject(message.payload) }.getOrNull() ?: continue
                when (message.namespace) {
                    HEART -> if (json.optString("type") == "PING") send(message.source, HEART, JSONObject().put("type", "PONG"))
                    // Somebody else took the TV over, or closed its player.
                    CONNECTION -> if (json.optString("type") == "CLOSE" && message.source == app) throw EOFException()
                    else -> {
                        json.optJSONObject("status")?.optJSONObject("volume")?.let { listener.volume(it.optDouble("level", 1.0).toFloat()) }
                        val answers = waiting[json.optInt("requestId")]
                        if (answers != null) answers.put(json)
                        else if (json.optString("type") == "MEDIA_STATUS" && !loading) report(json)
                    }
                }
            }
        } catch (_: Exception) {
            leave()
        }
    }

    private fun report(json: JSONObject) {
        val status = json.optJSONArray("status")?.optJSONObject(0) ?: return
        media = status.optInt("mediaSessionId", media)
        status.optJSONObject("media")?.optDouble("duration", 0.0)?.takeIf { it > 0 }?.let { duration = (it * 1000).toLong() }
        val state = when (status.optString("playerState")) {
            "PLAYING" -> TvState.PLAYING
            "PAUSED" -> TvState.PAUSED
            "IDLE" -> when (status.optString("idleReason")) {
                "FINISHED" -> TvState.ENDED
                "ERROR" -> TvState.FAILED
                "" -> TvState.LOADING
                else -> TvState.STOPPED
            }
            else -> TvState.LOADING
        }
        listener.status(TvStatus(state, (status.optDouble("currentTime", 0.0) * 1000).toLong(), duration, status.optDouble("playbackRate", 1.0).toFloat().takeIf { it > 0 } ?: 1f))
    }

    private fun beat() {
        var beats = 0
        try {
            while (!closed) {
                Thread.sleep(5_000)
                if (closed) return
                send(RECEIVER, HEART, JSONObject().put("type", "PING"))
                // Puts the time shown on the phone right again, which otherwise counts on by itself.
                if (++beats % 2 == 0 && media != 0) send(app, MEDIA, JSONObject().put("type", "GET_STATUS").put("requestId", requests.getAndIncrement()))
            }
        } catch (_: Exception) {
            leave()
        }
    }

    private fun leave() {
        val told = synchronized(this) { closed.also { closed = true } }
        runCatching { socket.close() }
        waiting.values.forEach { it.offer(JSONObject().put("type", GONE)) }
        if (!told) listener.lost()
    }

    companion object {
        private const val ME = "sender-0"
        private const val RECEIVER = "receiver-0"
        private const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        private const val HEART = "urn:x-cast:com.google.cast.tp.heartbeat"
        private const val RECEIVING = "urn:x-cast:com.google.cast.receiver"
        private const val MEDIA = "urn:x-cast:com.google.cast.media"
        /** Google's own player for anything, which needs no registering. */
        private const val PLAYER = "CC1AD845"
        private const val GONE = "gone"
        private const val MOST = 1 shl 20

        /**
         * A Chromecast makes its own certificate, so there's nobody to vouch for it and it's taken as it is.
         * This is for this one connection within the home network, which carries only what is being played.
         */
        private fun connect(host: String, port: Int): Socket {
            val anyone = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>?, type: String?) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>?, type: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(anyone), SecureRandom()) }
            val plain = Socket()
            try {
                plain.connect(InetSocketAddress(host, port), 5_000)
                // Its heartbeat answers every few seconds, so a long silence means it's gone.
                plain.soTimeout = 20_000
                return tls.socketFactory.createSocket(plain, host, port, true).also { (it as javax.net.ssl.SSLSocket).startHandshake() }
            } catch (e: IOException) {
                plain.close()
                throw e
            }
        }
    }
}
