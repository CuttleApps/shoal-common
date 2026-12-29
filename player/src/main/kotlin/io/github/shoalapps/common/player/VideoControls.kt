@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.shoalapps.common.player

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitVerticalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.shoalapps.common.expressive.rememberMorphShape
import io.github.shoalapps.common.expressive.rememberSpin
import io.github.shoalapps.common.ui.AppLanguage
import io.github.shoalapps.common.ui.LocalisedIcon as Icon
import io.github.shoalapps.common.ui.LocalisedText as Text
import kotlinx.coroutines.delay

/** The window a composable is in, whatever is wrapped around it. */
internal fun Context.activity(): Activity? = generateSequence(this) { (it as? ContextWrapper)?.baseContext }.filterIsInstance<Activity>().firstOrNull()

/**
 * The controls on top of every app's video, and its gestures. Tap to show or hide them, double-tap a side to
 * seek and tap on to go further, and hold for double speed. They leave after three seconds of playing.
 *
 * [top] and [bottom] hold the app's own buttons; call what they're given when one is pressed, so the controls
 * stay. [over] draws on top whether the controls show or not, and is told which.
 */
@Composable
fun VideoControls(
    video: VideoHandle,
    fullscreen: Boolean,
    /** The button at the start of the top row. None if the app has a way out elsewhere. */
    onLeave: (() -> Unit)?,
    modifier: Modifier = Modifier,
    leaveIcon: ImageVector = if (fullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.KeyboardArrowDown,
    leaveLabel: String = "Minimise",
    /** The button in the corner. None if there's nothing to change to. */
    onFullscreen: (() -> Unit)? = null,
    title: String? = null,
    /** After the time, such as the chapter's name. */
    note: String? = null,
    tapSeconds: Int = 10,
    /** Swiping up and down in full screen changes brightness on the left and volume on the right. */
    levels: Boolean = false,
    /** Keeps the controls up, for sound with no picture or while one of the app's menus is open. */
    stay: Boolean = false,
    padding: PaddingValues = PaddingValues(),
    parts: List<SeekPart> = emptyList(),
    marks: List<Long> = emptyList(),
    preview: (@Composable (ms: Long, widest: Dp) -> Unit)? = null,
    onVisible: (Boolean) -> Unit = {},
    top: @Composable RowScope.(poke: () -> Unit) -> Unit = {},
    bottom: @Composable RowScope.(poke: () -> Unit) -> Unit = {},
    over: @Composable BoxScope.(visible: Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    var visible by remember { mutableStateOf(true) }
    // Bumped by anything you do, so the controls don't leave while you're using them.
    var pokes by remember { mutableIntStateOf(0) }
    val poke = { pokes++; Unit }
    var seekHint by remember { mutableStateOf<String?>(null) }
    var swipeHint by remember { mutableStateOf<String?>(null) }
    var scrubMs by remember { mutableStateOf<Long?>(null) }
    var holding by remember { mutableStateOf(false) }
    val screenReader = remember { (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager).isTouchExplorationEnabled }

    LaunchedEffect(visible, video.playing, pokes, stay) {
        if (visible && video.playing && !stay && !screenReader) {
            delay(3000)
            visible = false
        }
    }
    LaunchedEffect(video.ended, stay) { if (video.ended || stay) visible = true }
    LaunchedEffect(visible) { onVisible(visible) }
    LaunchedEffect(seekHint) { if (seekHint != null) { delay(700); seekHint = null } }
    LaunchedEffect(swipeHint) { if (swipeHint != null) { delay(900); swipeHint = null } }

    // The gestures outlive a composition, so they reach the newest of these.
    val now by rememberUpdatedState(video)
    val each by rememberUpdatedState(tapSeconds)
    val tapSeek = remember { TapSeek() }
    fun seekTap(left: Boolean, double: Boolean): Boolean {
        val at = SystemClock.uptimeMillis()
        val steps = if (double) tapSeek.doubleTap(left, at) else tapSeek.tap(left, at)
        if (steps == 0) return false
        now.seekBy((if (left) -1000L else 1000L) * each * steps)
        val gone = each * tapSeek.steps
        seekHint = if (left) "« ${gone}s" else "${gone}s »"
        return true
    }
    // Rotating or closing mid-hold must not leave the video at double speed.
    DisposableEffect(video) { onDispose { video.hold(false); holding = false } }
    val activity = remember(context) { context.activity() }
    // Give the screen its normal brightness back when leaving full screen.
    DisposableEffect(fullscreen) { onDispose { activity?.brightness(WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE) } }

    Box(
        modifier
            .fillMaxSize()
            .testTag("videoControls")
            .pointerInput(Unit) {
                var held = false
                detectTapGestures(
                    onPress = {
                        try { tryAwaitRelease() } finally {
                            if (held) { held = false; now.hold(false); holding = false }
                        }
                    },
                    onLongPress = { held = true; holding = now.hold(true) },
                    onTap = { if (!seekTap(it.x < size.width / 2f, false)) { visible = !visible; poke() } },
                    onDoubleTap = { seekTap(it.x < size.width / 2f, true) },
                )
            }
            .then(if (fullscreen && levels && activity != null) Modifier.levelSwipes(activity) { swipeHint = it } else Modifier),
    ) {
        if (holding) Text(
            "2x",
            localise = false,
            color = Color.White,
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(padding)
                .padding(top = 12.dp)
                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50))
                .padding(horizontal = 14.dp, vertical = 6.dp),
        )
        AnimatedVisibility(visible && !holding, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.42f)).padding(padding)) {
                Row(Modifier.fillMaxWidth().align(Alignment.TopStart).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (onLeave != null) ControlButton(leaveIcon, leaveLabel, onLeave)
                    Text(
                        title.orEmpty(), localise = false, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                    )
                    top(poke)
                }

                // Out of the way while you drag, so the picture of the moment can be seen.
                if (scrubMs == null) Row(
                    Modifier.align(Alignment.Center),
                    horizontalArrangement = Arrangement.spacedBy(28.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { video.seekBy(-10_000); poke() }) {
                        Icon(Icons.Rounded.Replay10, "Back 10 seconds", tint = Color.White, modifier = Modifier.size(32.dp))
                    }
                    PlayPauseButton(video.playing, video.waiting, video.ended) { video.toggle(); poke() }
                    IconButton(onClick = { video.seekBy(10_000); poke() }) {
                        Icon(Icons.Rounded.Forward10, "Forward 10 seconds", tint = Color.White, modifier = Modifier.size(32.dp))
                    }
                }

                Column(Modifier.fillMaxWidth().align(Alignment.BottomStart).padding(horizontal = 12.dp)) {
                    // While dragging, the bubble above your finger has the time, and needs this room.
                    Row(Modifier.alpha(if (scrubMs == null) 1f else 0f), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            clockTime(video.positionMs) + (if (video.durationMs > 0) " / ${clockTime(video.durationMs)}" else "") +
                                note?.takeIf { it.isNotBlank() }?.let { "  •  $it" }.orEmpty(),
                            localise = false,
                            color = Color.White,
                            fontSize = 12.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        bottom(poke)
                        if (onFullscreen != null) ControlButton(if (fullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen, "Fullscreen") { onFullscreen(); poke() }
                    }
                    if (video.durationMs > 0) SeekBar(
                        positionMs = video.positionMs,
                        durationMs = video.durationMs,
                        bufferedMs = video.bufferedMs,
                        onSeek = { video.seekTo(it); poke() },
                        onDragging = poke,
                        onScrub = { scrubMs = it },
                        parts = parts,
                        marks = marks,
                        preview = preview,
                    )
                }
            }
        }

        // The controls come up with the tap, so the way to carry on is where the finger already is.
        if (video.waiting && !visible) {
            Box(
                Modifier.align(Alignment.Center).size(64.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f))
                    .clickable(onClickLabel = AppLanguage.text("Pause")) { video.toggle(); visible = true; poke() }.testTag("bufferingPause"),
                contentAlignment = Alignment.Center,
            ) {
                LoadingIndicator(Modifier.size(48.dp), color = Color.White)
            }
        }
        VideoHint(swipeHint, Modifier.align(Alignment.TopCenter).padding(top = 32.dp))
        VideoHint(seekHint, Modifier.align(Alignment.Center), localise = false)
        over(visible)
    }
}

/** A white button for the controls. */
@Composable
fun ControlButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, label, tint = Color.White) }
}

@Composable
private fun VideoHint(text: String?, modifier: Modifier, localise: Boolean = true) {
    // Kept while it fades, or it would shrink to nothing first.
    var last by remember { mutableStateOf("") }
    if (text != null) last = text
    AnimatedVisibility(text != null, enter = fadeIn() + scaleIn(initialScale = 0.7f), exit = fadeOut(), modifier = modifier) {
        Surface(shape = RoundedCornerShape(50), color = Color.Black.copy(alpha = 0.6f)) {
            Text(last, localise = localise, color = Color.White, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }
}

private fun Activity.brightness(level: Float) {
    window?.let { w -> w.attributes = w.attributes.apply { screenBrightness = level } }
}

private fun Modifier.levelSwipes(activity: Activity, say: (String) -> Unit): Modifier = pointerInput(activity) {
    val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    var left = true
    // Volume goes in whole steps; what's left of one waits for the next movement.
    var rest = 0f
    detectVerticalDragGestures(onDragStart = { left = it.x < size.width / 2f; rest = 0f }) { change, dy ->
        change.consume()
        val delta = -dy / size.height
        if (left) {
            val before = activity.window.attributes.screenBrightness.let { if (it < 0) 0.5f else it }
            val level = (before + delta).coerceIn(0.01f, 1f)
            activity.brightness(level)
            say("Brightness ${(level * 100).toInt()}%")
        } else {
            val most = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val moved = rest + delta * most * 1.5f
            val steps = moved.toInt()
            rest = moved - steps
            if (steps != 0) audio.setStreamVolume(AudioManager.STREAM_MUSIC, (audio.getStreamVolume(AudioManager.STREAM_MUSIC) + steps).coerceIn(0, most), 0)
            say("Volume ${audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / most}%")
        }
    }
}

/**
 * Swiping down leaves full screen. A swipe that begins at the very top is left to Android, which
 * uses it to bring back the status bar and notifications.
 */
fun Modifier.swipeDownToExit(onExit: () -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.position.y < 48.dp.toPx()) return@awaitEachGesture
        val start = awaitVerticalTouchSlopOrCancellation(down.id) { change, over -> if (over > 0) change.consume() }
            ?: return@awaitEachGesture
        var left = false
        verticalDrag(start.id) { change ->
            change.consume()
            if (!left && change.position.y - down.position.y > 56.dp.toPx()) { left = true; onExit() }
        }
    }
}

/** Big play button whose shape morphs between circle (paused) and rounded square (playing). */
@Composable
fun PlayPauseButton(playing: Boolean, waiting: Boolean, ended: Boolean = false, onClick: () -> Unit) {
    val spin = if (waiting) rememberSpin(3_000) else 0f
    val shape = rememberMorphShape(
        from = MaterialShapes.Cookie9Sided,
        to = MaterialShapes.Square,
        target = if (playing) 1f else 0f,
        rotateBy = 90f,
    )
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.88f else 1f, MaterialTheme.motionScheme.fastSpatialSpec(), label = "press")
    FilledIconButton(
        onClick = onClick,
        interactionSource = source,
        shape = shape,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
        modifier = Modifier.size(76.dp).graphicsLayer { scaleX = scale; scaleY = scale; rotationZ = spin },
    ) {
        if (waiting) {
            val pause = AppLanguage.text("Pause")
            LoadingIndicator(Modifier.size(40.dp).semantics { contentDescription = pause }.graphicsLayer { rotationZ = -spin })
        } else {
            AnimatedContent(
                if (ended) 2 else if (playing) 1 else 0,
                transitionSpec = { (scaleIn(initialScale = 0.5f) + fadeIn()) togetherWith (scaleOut(targetScale = 0.5f) + fadeOut()) },
                label = "playIcon",
            ) {
                when (it) {
                    2 -> Icon(Icons.Rounded.Replay, "Play again", Modifier.size(36.dp))
                    1 -> Icon(Icons.Rounded.Pause, "Pause", Modifier.size(36.dp))
                    else -> Icon(Icons.Rounded.PlayArrow, "Play", Modifier.size(36.dp))
                }
            }
        }
    }
}
