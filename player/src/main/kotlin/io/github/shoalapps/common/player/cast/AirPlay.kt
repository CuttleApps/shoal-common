package io.github.shoalapps.common.player.cast

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.UUID
import kotlin.concurrent.thread

/** The TV wants the code it shows on its screen typed in. */
internal class CodeNeeded : IOException("The TV wants its code")

/** What a TV says about itself when it's found on the network. */
internal class AirPlayFeatures(records: Map<String, String>) {
    private val bits = (records["features"] ?: records["ft"]).orEmpty().split(',')
        .mapNotNull { it.trim().removePrefix("0x").toLongOrNull(16) }
        .let { p -> (p.getOrNull(0) ?: 0L) or ((p.getOrNull(1) ?: 0L) shl 32) }
    private val flags = (records["sf"] ?: records["flags"]).orEmpty().removePrefix("0x").toLongOrNull(16) ?: 0L
    private fun has(bit: Int) = bits ushr bit and 1L == 1L

    /** Speakers such as a HomePod can't. */
    val playsVideo = has(0) || has(49)
    /** The newer protocol, where everything is sealed. */
    val second = has(38) || has(48)
    val wantsCode = flags and 0x208L != 0L
    /** Only people in the TV owner's home, which needs an Apple account. */
    val closedToOthers = records["acl"] == "1" || records["act"] == "2"
}

/** The sealed part of a connection, once both sides have the keys. */
private class SealedInput(input: InputStream, private val seal: Sealed) : InputStream() {
    private val input = DataInputStream(input)
    private var piece = ByteArrayInputStream(ByteArray(0))
    private fun fill(): Boolean {
        while (piece.available() == 0) {
            val size = ByteArray(2)
            val first = input.read()
            if (first < 0) return false
            size[0] = first.toByte(); size[1] = input.readByte()
            val n = (size[0].toInt() and 0xFF) or (size[1].toInt() and 0xFF shl 8)
            piece = ByteArrayInputStream(seal.open(size, ByteArray(n + 16).also(input::readFully)))
        }
        return true
    }
    override fun read(): Int = if (fill()) piece.read() else -1
    override fun read(b: ByteArray, off: Int, len: Int): Int = if (len == 0) 0 else if (fill()) piece.read(b, off, len) else -1
}

internal class Answer(val code: Int, val headers: Map<String, String>, val body: ByteArray)

/** Web-like messages over one connection, one at a time. */
internal class AirPlayWire(private val socket: Socket) {
    private var input: InputStream = socket.getInputStream().buffered()
    private var seal: Sealed? = null
    private var count = 0
    private val id = "%016X".format(java.security.SecureRandom().nextLong())
    val session = java.security.SecureRandom().nextInt().toLong() and 0xFFFFFFFFL

    fun seal(outKey: ByteArray, inKey: ByteArray) {
        val seal = Sealed(outKey, inKey)
        input = SealedInput(input, seal)
        this.seal = seal
    }

    /** The protocol's own kind of message, numbered. */
    @Synchronized
    fun rtsp(method: String, path: String = "rtsp://${socket.localAddress.hostAddress}/$session", body: Any? = null) = ask(
        method, path, body?.let(Plist::write) ?: ByteArray(0), "RTSP/1.0",
        buildMap {
            put("User-Agent", "AirPlay/550.10"); put("DACP-ID", id); put("Active-Remote", session.toString()); put("Client-Instance", id)
            put("CSeq", (count++).toString())
            if (body != null) put("Content-Type", PLIST)
        },
    )

    @Synchronized
    fun ask(method: String, path: String, body: ByteArray = ByteArray(0), protocol: String = "HTTP/1.1", headers: Map<String, String> = emptyMap()): Answer {
        val head = buildString {
            append("$method $path $protocol\r\n")
            headers.forEach { (k, v) -> append("$k: $v\r\n") }
            if (body.isNotEmpty() || method == "POST") append("Content-Length: ${body.size}\r\n")
            append("\r\n")
        }.toByteArray()
        socket.getOutputStream().run { write(seal?.seal(head + body) ?: (head + body)); flush() }
        return readMessage(input).let { (first, fields, content) ->
            Answer(first.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("Not an answer"), fields, content)
        }
    }

    companion object {
        const val PLIST = "application/x-apple-binary-plist"

        /** First line, headers in small letters, and body. */
        fun readMessage(input: InputStream): Triple<String, Map<String, String>, ByteArray> {
            fun line(): String {
                val out = ByteArrayOutputStream()
                while (true) {
                    val b = input.read()
                    if (b < 0) throw IOException("The TV went away")
                    if (b == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
                    if (out.size() > 16_384) throw IOException("Not an answer")
                    out.write(b)
                }
            }
            val first = line()
            val headers = HashMap<String, String>()
            while (true) {
                val next = line()
                if (next.isEmpty()) break
                headers[next.substringBefore(':').trim().lowercase(Locale.ROOT)] = next.substringAfter(':', "").trim()
            }
            val size = headers["content-length"]?.toIntOrNull() ?: 0
            if (size !in 0..(4 shl 20)) throw IOException("Answer too long")
            return Triple(first, headers, ByteArray(size).also { DataInputStream(input).readFully(it) })
        }
    }
}

/**
 * Plays on an Apple TV, or a TV with AirPlay built in. Apple has no way for Android apps to do this, so it
 * follows what others found out, above all the pyatv project (MIT licence), and Apple could change it.
 *
 * [saved] is what an earlier pairing gave. When the TV wants its code and there's none, this throws
 * [CodeNeeded] and the TV shows the code; then [AirPlayPairing] takes it.
 */
internal class AirPlay(host: String, port: Int, private val features: AirPlayFeatures, saved: PairedKeys?, name: String, private val listener: TvListener) : TvSession {
    private val socket = Socket().apply { connect(InetSocketAddress(host, port), 5_000); soTimeout = 15_000; tcpNoDelay = true }
    private val wire = AirPlayWire(socket)
    private val clock = DatagramSocket(InetSocketAddress(socket.localAddress, 0))
    private var events: Socket? = null
    private val play = UUID.randomUUID().toString()
    @Volatile private var closed = false
    @Volatile private var started = false
    @Volatile private var last = TvStatus(TvState.LOADING)
    @Volatile private var following: Thread? = null

    override val phone: java.net.InetAddress get() = socket.localAddress
    override val changesSpeed get() = false
    override val changesVolume get() = false

    init {
        try {
            if (features.second) {
                val secret = unlock(host, port, saved)
                wire.seal(Crypto.derive(secret, "Control-Salt", "Control-Write-Encryption-Key"), Crypto.derive(secret, "Control-Salt", "Control-Read-Encryption-Key"))
                thread(name = "AirPlay clock", isDaemon = true) { tellTime() }
                open(host, secret, name)
                thread(name = "AirPlay heartbeat", isDaemon = true) { beat() }
            }
        } catch (e: Exception) {
            closed = true
            shut()
            throw e as? IOException ?: IOException(e)
        }
    }

    private fun unlock(host: String, port: Int, saved: PairedKeys?): ByteArray {
        val pairing = Pairing(wire::pair)
        try {
            if (saved != null) return pairing.verify(saved)
            if (!features.wantsCode) return pairing.once()
        } catch (_: PairingRefused) {
            // It forgot this phone, or was set to ask since. A new pairing sorts out both.
        }
        throw CodeNeeded()
    }

    private fun open(host: String, secret: ByteArray, name: String) {
        val answer = wire.rtsp("SETUP", body = mapOf(
            "deviceID" to PHONE, "macAddress" to PHONE, "sessionUUID" to UUID.randomUUID().toString().uppercase(Locale.ROOT),
            "timingPort" to clock.localPort, "timingProtocol" to "NTP", "isMultiSelectAirPlay" to true, "groupContainsGroupLeader" to false,
            "model" to "iPhone14,3", "name" to name, "osName" to "iPhone OS", "osVersion" to "16.5", "osBuildVersion" to "20F66",
            "senderSupportsRelay" to false, "sourceVersion" to "690.7.1", "statsCollectionEnabled" to false,
        ))
        if (answer.code !in 200..299) throw IOException("The TV refused to start, ${answer.code}")
        val port = (Plist.readMap(answer.body)["eventPort"] as? Number)?.toInt() ?: 0
        if (port > 0) {
            // The TV talks back here. Nothing it says is needed, but it stops if nobody listens.
            var tries = 0
            while (events == null) {
                val back = Socket()
                try { back.connect(InetSocketAddress(host, port), 3_000); events = back } catch (e: IOException) {
                    back.close()
                    if (++tries == 5) throw e
                    Thread.sleep(500)
                }
            }
            val seal = Sealed(Crypto.derive(secret, "Events-Salt", "Events-Read-Encryption-Key"), Crypto.derive(secret, "Events-Salt", "Events-Write-Encryption-Key"))
            thread(name = "AirPlay events", isDaemon = true) { listen(events!!, seal) }
        }
        wire.rtsp("RECORD")
    }

    override fun load(item: TvItem) {
        following?.interrupt()
        started = false
        last = TvStatus(TvState.LOADING, item.startMs)
        listener.status(last)
        val seconds = item.startMs / 1000.0
        val body: Map<String, Any> = if (features.second) mapOf(
            "Content-Location" to item.url, "Start-Position-Seconds" to seconds, "uuid" to play, "streamType" to 1, "mediaType" to "file",
            "mightSupportStorePastisKeyRequests" to true, "playbackRestrictions" to 0, "volume" to 1.0, "rate" to 1.0, "referenceRestrictions" to 3,
            "SenderMACAddress" to PHONE, "model" to "iPhone14,3", "osBuildVersion" to "20F66", "clientBundleID" to "io.github.shoalapps", "clientProcName" to "Cuttle",
        ) else mapOf("Content-Location" to item.url, "Start-Position" to seconds, "X-Apple-Session-ID" to play)
        var answer: Answer
        var tries = 0
        do {
            if (tries > 0) Thread.sleep(1_000)
            answer = wire.ask("POST", "/play", Plist.write(body), headers = mapOf(
                "User-Agent" to if (features.second) "AirPlay/550.10" else "MediaControl/1.0", "Content-Type" to AirPlayWire.PLIST,
                "X-Apple-ProtocolVersion" to "1", "X-Apple-Session-ID" to play, "X-Apple-Stream-ID" to "1",
            ))
            // Now and then the TV fails for no reason of its own, and does it on being asked again.
        } while (answer.code == 500 && ++tries < 3)
        if (answer.code !in 200..299) { last = TvStatus(TvState.FAILED); listener.status(last); return }
        if (features.second) {
            wire.rtsp("PUT", "/setProperty?actionAtItemEnd", mapOf("value" to 0))
            // It waits, paused, until told.
            rate(1f)
        }
        following = thread(name = "AirPlay following", isDaemon = true) { follow() }
    }

    override fun play() { rate(1f) }
    override fun pause() { rate(0f) }
    private fun rate(rate: Float) = command("/rate?value=%.6f".format(Locale.ROOT, rate))
    override fun seekTo(ms: Long) { command("/scrub?position=%.6f".format(Locale.ROOT, ms / 1000.0)) }
    override fun speed(speed: Float) = Unit
    override fun volume(level: Float) = Unit

    private fun command(path: String): Answer = if (features.second) wire.rtsp("POST", path) else wire.ask("POST", path, headers = mapOf("User-Agent" to "MediaControl/1.0", "X-Apple-Session-ID" to play))

    /** AirPlay is asked how far it is rather than telling. */
    private fun follow() {
        var silent = 0
        try {
            while (!closed && Thread.currentThread() === following) {
                Thread.sleep(1_000)
                val info = Plist.readMap(wire.ask("GET", "/playback-info", headers = mapOf("User-Agent" to "MediaControl/1.0", "X-Apple-Session-ID" to play)).body)
                if (Thread.currentThread() !== following) return
                if (info["error"] != null) { last = TvStatus(TvState.FAILED); listener.status(last); return }
                val duration = (info["duration"] as? Number)?.toDouble()
                if (duration == null) {
                    // Nothing on: not yet, or not any more.
                    if (++silent < if (started) 2 else 30) continue
                    last = last.copy(state = if (!started) TvState.FAILED else if (last.nearEnd()) TvState.ENDED else TvState.STOPPED)
                    listener.status(last)
                    return
                }
                silent = 0
                started = true
                val rate = (info["rate"] as? Number)?.toDouble() ?: 0.0
                val position = ((info["position"] as? Number)?.toDouble() ?: 0.0) * 1000
                val length = if (duration.isFinite()) (duration * 1000).toLong() else 0
                val now = TvStatus(if (rate > 0) TvState.PLAYING else TvState.PAUSED, position.toLong(), length)
                last = when {
                    info["readyToPlay"] == false || rate > 0 && info["playbackBufferEmpty"] == true && info["playbackLikelyToKeepUp"] == false -> now.copy(state = TvState.LOADING)
                    rate == 0.0 && now.nearEnd() -> now.copy(state = TvState.ENDED)
                    else -> now
                }
                listener.status(last)
                if (last.state == TvState.ENDED) return
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
            leave()
        }
    }

    private fun TvStatus.nearEnd() = durationMs > 0 && positionMs >= durationMs - 1_500

    private fun beat() {
        try {
            while (!closed) { Thread.sleep(2_000); if (!closed) wire.rtsp("POST", "/feedback") }
        } catch (_: Exception) { leave() }
    }

    private fun listen(from: Socket, seal: Sealed) {
        try {
            val input = SealedInput(from.getInputStream(), seal)
            while (!closed) {
                val (_, headers, _) = AirPlayWire.readMessage(input)
                val answer = "RTSP/1.0 200 OK\r\nContent-Length: 0\r\nAudio-Latency: 0\r\n" + headers["cseq"]?.let { "CSeq: $it\r\n" }.orEmpty() + "\r\n"
                from.getOutputStream().run { write(seal.seal(answer.toByteArray())); flush() }
            }
        } catch (_: Exception) { /* The main connection notices when the TV is gone. */ }
    }

    /** The TV asks what time the phone thinks it is, to keep in step. */
    private fun tellTime() {
        val packet = DatagramPacket(ByteArray(128), 128)
        try {
            while (!closed) {
                packet.length = 128
                clock.receive(packet)
                if (packet.length < 32) continue
                val now = System.currentTimeMillis()
                val out = ByteArray(32)
                out[0] = packet.data[0]; out[1] = 0xD3.toByte(); out[3] = 7
                packet.data.copyInto(out, 8, 24, 32)
                val seconds = now / 1000 + 2_208_988_800L
                val part = (now % 1000 shl 32) / 1000
                for (i in 0 until 4) {
                    val shift = 24 - 8 * i
                    out[16 + i] = (seconds ushr shift).toByte(); out[24 + i] = out[16 + i]
                    out[20 + i] = (part ushr shift).toByte(); out[28 + i] = out[20 + i]
                }
                clock.send(DatagramPacket(out, 32, packet.socketAddress))
            }
        } catch (_: IOException) { }
    }

    override fun close() {
        if (closed) return
        closed = true
        following?.interrupt()
        runCatching { socket.soTimeout = 2_000; command("/stop"); if (features.second) wire.rtsp("TEARDOWN") }
        shut()
    }

    private fun leave() {
        val told = synchronized(this) { closed.also { closed = true } }
        shut()
        if (!told) listener.lost()
    }

    private fun shut() { listOf(socket, clock, events).forEach { runCatching { it?.close() } } }

    companion object {
        /** AirPlay wants an address to know the phone by. Android won't say the real one, and this is nobody's. */
        private const val PHONE = "02:43:55:54:54:4C"
    }
}

private fun AirPlayWire.pair(path: String, body: ByteArray, kind: Int): ByteArray {
    val answer = ask("POST", path, body, headers = mapOf("User-Agent" to "AirPlay/320.20", "Connection" to "keep-alive", "X-Apple-HKP" to "$kind", "Content-Type" to "application/octet-stream"))
    if (answer.code !in 200..299) throw PairingRefused("The TV refused $path, ${answer.code}")
    return answer.body
}

/** Pairing with a TV for good. It shows its code as soon as this is made. */
internal class AirPlayPairing(host: String, port: Int) : java.io.Closeable {
    private val socket = Socket().apply { connect(InetSocketAddress(host, port), 5_000); soTimeout = 30_000 }
    private val pairing = Pairing(AirPlayWire(socket)::pair)
    init { try { pairing.showCode() } catch (e: Exception) { socket.close(); throw e } }
    fun finish(code: String): PairedKeys = pairing.pair(code)
    override fun close() = socket.close()
}
