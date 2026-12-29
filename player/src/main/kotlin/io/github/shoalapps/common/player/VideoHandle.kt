package io.github.shoalapps.common.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.media3.common.C
import androidx.media3.common.Player
import kotlinx.coroutines.delay

/** What the shared controls need from a video, whichever engine plays it, on this phone or on a TV. */
@Stable
interface VideoHandle {
    /** Moving right now. */
    val playing: Boolean
    /** Meant to be playing, but still loading. */
    val waiting: Boolean
    val ended: Boolean
    val positionMs: Long
    /** 0 while it isn't known, and for live video. */
    val durationMs: Long
    val bufferedMs: Long
    fun play()
    fun pause()
    fun seekTo(ms: Long)
    /** Plays fast while a finger is held down. Gives back whether it does. */
    fun hold(fast: Boolean): Boolean = false

    fun toggle() = when {
        ended -> { seekTo(0); play() }
        playing || waiting -> pause()
        else -> play()
    }
    fun seekBy(ms: Long) = seekTo((positionMs + ms).coerceIn(0, durationMs.takeIf { it > 0 } ?: Long.MAX_VALUE))
}

const val HOLD_SPEED = 2f

/** A Media3 player as a [VideoHandle]. It follows the player for as long as it's on screen. */
@Composable
fun rememberVideoHandle(player: Player): VideoHandle {
    val handle = remember(player) { Media3Handle(player) }
    DisposableEffect(handle) { handle.start(); onDispose { handle.stop() } }
    LaunchedEffect(handle) { while (true) { handle.look(); delay(250) } }
    return handle
}

private class Media3Handle(private val player: Player) : VideoHandle, Player.Listener {
    override var playing by mutableStateOf(player.isPlaying)
    override var waiting by mutableStateOf(false)
    override var ended by mutableStateOf(false)
    override var positionMs by mutableLongStateOf(player.currentPosition)
    override var durationMs by mutableLongStateOf(0L)
    override var bufferedMs by mutableLongStateOf(0L)
    private var before by mutableFloatStateOf(0f)

    fun start() { player.addListener(this); look() }
    fun stop() { hold(false); player.removeListener(this) }

    fun look() {
        playing = player.isPlaying
        waiting = player.playWhenReady && player.playbackState == Player.STATE_BUFFERING
        ended = player.playbackState == Player.STATE_ENDED
        positionMs = player.currentPosition
        durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0 && !player.isCurrentMediaItemLive } ?: 0
        bufferedMs = player.bufferedPosition
    }

    override fun onEvents(player: Player, events: Player.Events) = look()
    override fun play() { if (player.playbackState == Player.STATE_IDLE) player.prepare(); player.play() }
    override fun pause() = player.pause()
    override fun seekTo(ms: Long) { player.seekTo(ms); positionMs = ms }
    override fun hold(fast: Boolean): Boolean {
        if (fast && before == 0f && player.isPlaying) {
            before = player.playbackParameters.speed
            player.setPlaybackSpeed(HOLD_SPEED)
        } else if (!fast && before != 0f) {
            player.setPlaybackSpeed(before)
            before = 0f
        }
        return before != 0f
    }
}
