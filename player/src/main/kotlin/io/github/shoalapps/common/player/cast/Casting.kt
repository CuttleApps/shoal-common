package io.github.shoalapps.common.player.cast

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import io.github.shoalapps.common.player.VideoHandle
import kotlinx.coroutines.CancellationException
import java.util.concurrent.Executors

/** Where a video for a TV comes from. */
sealed interface CastSource {
    /** An address on the web. A playlist (HLS), or anything that needs [headers], goes through the phone. */
    class Web(val url: String, val mimeType: String, val headers: Map<String, String> = emptyMap()) : CastSource
    /** A file the TV gets from the phone. */
    class File(val file: CastFile, val mimeType: String) : CastSource
    /** Picture and sound in two MP4 files with an index, as YouTube has them. */
    class Together(val video: CastFile, val audio: CastFile) : CastSource
}

class CastVideo(val title: String, val source: CastSource, val subtitle: String? = null, val artwork: String? = null, val live: Boolean = false)

/**
 * Playing on a TV, for the whole app: one TV and one video at a time. It outlives any screen, so a video
 * goes on when the player is closed or the phone's screen goes off. Use it from the main thread.
 */
object Casting {
    enum class Stage { OFF, CONNECTING, CODE, ON }

    /** Where a video had got to when the TV was left, for the phone to carry on from. */
    class Left(val key: Any, val positionMs: Long)

    var tvs by mutableStateOf(emptyList<Tv>()); private set
    var stage by mutableStateOf(Stage.OFF); private set
    var tv by mutableStateOf<Tv?>(null); private set
    /** What went wrong last, in plain words, until something else is tried. */
    var problem by mutableStateOf<String?>(null); private set
    /** The app's own name for the video on the TV. */
    var key by mutableStateOf<Any?>(null); private set
    var video by mutableStateOf<CastVideo?>(null); private set
    var left by mutableStateOf<Left?>(null)
    /** From 0 to 1, or null when the TV's own remote is the only way. */
    var volume by mutableStateOf<Float?>(null); private set
    val on get() = stage == Stage.ON

    /** Called when a video on the TV ends by itself, so the app can start the next one with no screen open. */
    var onEnded: ((key: Any) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val work = Executors.newSingleThreadExecutor { r -> Thread(r, "Casting").apply { isDaemon = true } }
    private lateinit var app: Context
    private var receivers: Receivers? = null
    // Only touched on the work thread.
    private var session: TvSession? = null
    private var relay: Relay? = null
    private var pairing: AirPlayPairing? = null
    /** Goes up with every new connection, so what an older one still says is ignored. */
    private var visit = 0
    /** And with every new video. */
    @Volatile private var turn = 0
    private var status by mutableStateOf(TvStatus(TvState.LOADING))
    private var statusAt = 0L

    private fun prefs() = app.getSharedPreferences("casting", Context.MODE_PRIVATE)

    fun find(context: Context) {
        app = context.applicationContext
        if (receivers == null) receivers = Receivers(app) { tvs = it }
    }

    fun stopFinding() {
        receivers?.stop()
        receivers = null
        if (stage == Stage.OFF) problem = null
    }

    fun connect(context: Context, to: Tv) {
        app = context.applicationContext
        if (stage != Stage.OFF) leave()
        problem = null
        tv = to
        stage = Stage.CONNECTING
        join(to, ++visit)
    }

    private fun join(to: Tv, visit: Int) {
        val listener = listener(visit)
        val name = Build.MODEL ?: "Android"
        val saved = PairedKeys.load(prefs().getString(to.id, null))
        work.execute {
            try {
                val made = when (to.kind) {
                    Tv.Kind.GOOGLE_CAST -> GoogleCast(to.host, to.port, listener)
                    Tv.Kind.AIRPLAY -> AirPlay(to.host, to.port, AirPlayFeatures(to.records), saved, name, listener)
                }
                session = made
                relay = Relay(made.phone)
                main.post {
                    if (visit != this.visit) return@post
                    stage = Stage.ON
                    if (made.changesVolume && volume == null) volume = 0.5f
                    CastingService.start(app)
                }
            } catch (_: CodeNeeded) {
                try { pairing = AirPlayPairing(to.host, to.port); main.post { if (visit == this.visit) stage = Stage.CODE } }
                catch (_: Exception) { failed(visit, "Couldn't connect to the TV") }
            } catch (_: Exception) { failed(visit, "Couldn't connect to the TV") }
        }
    }

    /** The code the TV shows. */
    fun code(code: String) {
        val to = tv ?: return
        val visit = visit
        stage = Stage.CONNECTING
        problem = null
        work.execute {
            val now = pairing ?: return@execute
            pairing = null
            try {
                val keys = now.use { it.finish(code) }
                prefs().edit().putString(to.id, keys.save()).apply()
                main.post { if (visit == this.visit) join(to, visit) }
            } catch (_: PairingRefused) { failed(visit, "That code wasn't right. Try again.") } catch (_: Exception) { failed(visit, "Couldn't connect to the TV") }
        }
    }

    private fun failed(visit: Int, why: String) { main.post { if (visit == this.visit) { gone(); problem = why } } }

    /** Puts a video on the TV in place of the one there. [key] is the app's own name for it. */
    fun play(key: Any, video: CastVideo, startMs: Long = 0) {
        if (!on) return
        val visit = visit
        val turn = ++turn
        this.key = key
        this.video = video
        problem = null
        left = null
        update(TvStatus(TvState.LOADING, startMs))
        work.execute {
            val session = session ?: return@execute
            val relay = relay ?: return@execute
            try {
                val source = video.source
                val url = when (source) {
                    is CastSource.Web -> when {
                        source.mimeType.isPlaylist() -> relay.playlist(source.url, source.headers)
                        source.headers.isEmpty() -> source.url
                        else -> relay.file(WebFile(source.url, source.headers), source.mimeType)
                    }
                    is CastSource.File -> relay.file(source.file, source.mimeType)
                    is CastSource.Together -> relay.together(source.video, source.audio)
                }
                val type = when (source) { is CastSource.Web -> if (source.mimeType.isPlaylist()) Relay.HLS else source.mimeType; is CastSource.File -> source.mimeType; is CastSource.Together -> Relay.HLS }
                // Something newer may have been asked for while this was being looked up.
                if (turn != this.turn) return@execute
                session.load(TvItem(url, type, video.title, video.subtitle, video.artwork, startMs, video.live, mp4Pieces = source is CastSource.Together))
            } catch (_: Exception) {
                main.post { if (visit == this.visit && turn == this.turn) update(TvStatus(TvState.FAILED)) }
            }
        }
    }

    private fun String.isPlaylist() = "mpegurl" in lowercase()

    /** Says that this video can't go to the TV, which stays connected for the next. */
    fun refuse(why: String = "This video can't be played on a TV") { problem = why }

    /** Stops the TV and comes back to the phone. */
    fun leave() {
        if (stage == Stage.OFF) return
        val from = key
        val at = remote.positionMs
        val ended = status.state == TvState.ENDED
        visit++
        work.execute {
            session?.close(); session = null
            relay?.close(); relay = null
            pairing?.close(); pairing = null
        }
        gone()
        if (from != null && !ended) left = Left(from, at)
    }

    private fun gone() {
        stage = Stage.OFF
        tv = null
        key = null
        video = null
        volume = null
        main.removeCallbacks(tick)
        if (::app.isInitialized) CastingService.stop(app)
    }

    fun changeVolume(level: Float) {
        if (volume == null) return
        volume = level.coerceIn(0f, 1f)
        send { it.volume(level) }
    }

    private fun send(what: (TvSession) -> Unit) = work.execute { session?.let { s -> runCatching { what(s) } } }

    private fun listener(visit: Int) = object : TvListener {
        override fun status(status: TvStatus) { main.post { if (visit == this@Casting.visit && key != null) update(status) } }
        override fun volume(level: Float) { main.post { if (visit == this@Casting.visit) volume = level } }
        override fun lost() { main.post { if (visit == this@Casting.visit) { leave(); problem = "The TV was disconnected" } } }
    }

    private fun update(now: TvStatus) {
        val before = status.state
        status = now
        statusAt = SystemClock.elapsedRealtime()
        positionMs = now.positionMs
        main.removeCallbacks(tick)
        when (now.state) {
            TvState.PLAYING -> main.postDelayed(tick, 250)
            // Somebody stopped it with the TV's remote, or put something else on.
            TvState.STOPPED -> { leave(); return }
            TvState.FAILED -> problem = "The TV couldn't play this video"
            TvState.ENDED -> if (before != TvState.ENDED) key?.let { onEnded?.invoke(it) }
            else -> Unit
        }
        CastingService.refresh()
    }

    private var positionMs by mutableLongStateOf(0L)
    private var speedBefore by mutableFloatStateOf(0f)

    /** The TV only says now and then how far it is, so the time in between is counted here. */
    private val tick = object : Runnable {
        override fun run() {
            val gone = ((SystemClock.elapsedRealtime() - statusAt) * status.speed).toLong()
            positionMs = (status.positionMs + gone).let { if (status.durationMs > 0) it.coerceAtMost(status.durationMs) else it }
            main.postDelayed(this, 250)
        }
    }

    /** The video on the TV, for the same controls as one on the phone. */
    val remote: VideoHandle = object : VideoHandle {
        override val playing get() = status.state == TvState.PLAYING
        override val waiting get() = status.state == TvState.LOADING
        override val ended get() = status.state == TvState.ENDED || status.state == TvState.FAILED
        override val positionMs get() = this@Casting.positionMs
        override val durationMs get() = status.durationMs
        override val bufferedMs get() = 0L

        override fun play() {
            // A video that's over has left the TV, so it's sent again.
            val again = video
            if (ended && again != null) { this@Casting.play(key ?: return, again, this@Casting.positionMs.takeIf { status.state == TvState.FAILED } ?: 0); return }
            expect(status.copy(state = TvState.PLAYING, positionMs = positionMs)); send { it.play() }
        }
        override fun pause() { expect(status.copy(state = TvState.PAUSED, positionMs = positionMs)); send { it.pause() } }
        override fun seekTo(ms: Long) {
            if (ended) { if (ms > 0) video?.let { this@Casting.play(key ?: return, it, ms) }; return }
            expect(status.copy(positionMs = ms)); send { it.seekTo(ms) }
        }
        override fun hold(fast: Boolean): Boolean {
            // AirPlay has no speeds.
            if (tv?.kind != Tv.Kind.GOOGLE_CAST || fast && !playing) return false
            if (fast == (speedBefore != 0f)) return fast
            speedBefore = if (fast) status.speed else 0f
            val speed = if (fast) io.github.shoalapps.common.player.HOLD_SPEED else 1f
            send { it.speed(speed) }
            return fast
        }

        /** Shows what was asked for at once; the TV's own answer puts it right if it differs. */
        private fun expect(now: TvStatus) = update(now)
    }
}

/**
 * The handle to give the controls: [local], or the TV while the video named [key] is on it. While a TV is
 * connected, a new video goes there by itself, where [local] had got to, and comes back when the TV is left.
 * [video] looks up what to send, and gives null if this one can't be sent.
 */
@Composable
fun castable(key: Any?, local: VideoHandle, video: suspend () -> CastVideo?): VideoHandle {
    val make by rememberUpdatedState(video)
    val here by rememberUpdatedState(local)
    LaunchedEffect(key, Casting.on) {
        if (key == null || !Casting.on) return@LaunchedEffect
        // Opened again while it's on the TV: this phone stays quiet.
        if (Casting.key == key) { here.pause(); return@LaunchedEffect }
        val from = here.positionMs
        here.pause()
        val made = try { make() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        if (made != null) Casting.play(key, made, from) else { Casting.refuse(); here.play() }
    }
    LaunchedEffect(key, Casting.left) {
        val left = Casting.left ?: return@LaunchedEffect
        if (left.key == key) { here.seekTo(left.positionMs); Casting.left = null }
    }
    return if (Casting.on && key != null && Casting.key == key) Casting.remote else local
}
