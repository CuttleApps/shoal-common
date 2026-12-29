package io.github.shoalapps.common.player.cast

/** One video on its way to a TV: an address the TV itself can open. */
internal class TvItem(
    val url: String,
    val mimeType: String,
    val title: String,
    val subtitle: String?,
    val artwork: String?,
    val startMs: Long,
    val live: Boolean,
    /** For HLS: whether its pieces are MP4 rather than the older TS. A Chromecast wants to be told. */
    val mp4Pieces: Boolean = false,
)

internal enum class TvState { LOADING, PLAYING, PAUSED, ENDED, STOPPED, FAILED }

internal data class TvStatus(val state: TvState, val positionMs: Long = 0, val durationMs: Long = 0, val speed: Float = 1f)

/**
 * A connection to one TV. Every call waits for the network, so none of them belongs on the main thread.
 * Reports arrive on threads of the session's own.
 */
internal interface TvSession {
    /** The phone's own address as the TV sees it. */
    val phone: java.net.InetAddress
    val changesSpeed: Boolean
    val changesVolume: Boolean
    fun load(item: TvItem)
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    fun speed(speed: Float)
    fun volume(level: Float)
    /** Stops the video on the TV and leaves. */
    fun close()
}

internal interface TvListener {
    fun status(status: TvStatus)
    fun volume(level: Float) {}
    /** The connection broke. Not called after [TvSession.close]. */
    fun lost()
}
