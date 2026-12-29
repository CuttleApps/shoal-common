package io.github.shoalapps.common.player

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtMost
import androidx.compose.ui.unit.dp
import io.github.shoalapps.common.ui.AppLanguage
import io.github.shoalapps.common.ui.LocalisedText as Text

/** A stretch of the video in a colour of its own, such as an advert that's skipped. */
data class SeekPart(val startMs: Long, val endMs: Long, val color: Color)

/** Drag it or tap it. What you'd land on shows above your finger; [preview] draws that, or the time alone. */
@Composable
fun SeekBar(
    positionMs: Long,
    durationMs: Long,
    bufferedMs: Long,
    onSeek: (Long) -> Unit,
    onDragging: () -> Unit = {},
    onScrub: (Long?) -> Unit = {},
    parts: List<SeekPart> = emptyList(),
    /** Where chapters start. */
    marks: List<Long> = emptyList(),
    preview: (@Composable (ms: Long, widest: Dp) -> Unit)? = null,
) {
    var drag by remember { mutableStateOf<Float?>(null) }
    // The gestures below outlive a composition, so they reach the newest of these.
    val seek by rememberUpdatedState(onSeek)
    val dragging by rememberUpdatedState(onDragging)
    LaunchedEffect(drag, durationMs) { onScrub(drag?.let { (it * durationMs).toLong() }) }
    val frac = drag ?: if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val bufFrac = if (durationMs > 0) (bufferedMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val thumb by animateDpAsState(if (drag != null) 9.dp else 6.dp, label = "thumb")
    val track by animateDpAsState(if (drag != null) 6.dp else 4.dp, label = "track")
    val primary = MaterialTheme.colorScheme.primary
    val name = AppLanguage.text("Position in the video")

    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val dragFrac = drag
        if (dragFrac != null && durationMs > 0) {
            val ms = (dragFrac * durationMs).toLong()
            // Takes no room of its own, so the bar stays under your finger.
            Box(Modifier.layout { measurable, constraints ->
                val bubble = measurable.measure(Constraints(maxWidth = constraints.maxWidth))
                val x = (constraints.maxWidth * dragFrac - bubble.width / 2f).toInt()
                    .coerceIn(0, (constraints.maxWidth - bubble.width).coerceAtLeast(0))
                layout(constraints.maxWidth, 0) { bubble.place(x, -bubble.height) }
            }) {
                if (preview != null) preview(ms, (this@BoxWithConstraints.maxWidth * 0.42f).coerceAtMost(220.dp))
                else Text(
                    clockTime(ms),
                    localise = false,
                    color = Color.White,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
        }
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(28.dp)
                .testTag("seekBar")
                .semantics {
                    contentDescription = name
                    stateDescription = "${clockTime(positionMs)} / ${clockTime(durationMs)}"
                    progressBarRangeInfo = ProgressBarRangeInfo(frac, 0f..1f)
                    setProgress { to -> seek((to.coerceIn(0f, 1f) * durationMs).toLong()); true }
                }
                .pointerInput(durationMs) {
                    detectHorizontalDragGestures(
                        onDragStart = { drag = (it.x / size.width).coerceIn(0f, 1f); dragging() },
                        onDragEnd = { drag?.let { seek((it * durationMs).toLong()) }; drag = null },
                        onDragCancel = { drag = null },
                    ) { change, _ ->
                        drag = (change.position.x / size.width).coerceIn(0f, 1f)
                        dragging()
                    }
                }
                .pointerInput(durationMs) {
                    detectTapGestures { seek(((it.x / size.width).coerceIn(0f, 1f) * durationMs).toLong()) }
                },
        ) {
            val h = track.toPx()
            val y = size.height / 2f - h / 2f
            val r = CornerRadius(h / 2f)
            drawRoundRect(Color.White.copy(alpha = 0.25f), Offset(0f, y), Size(size.width, h), r)
            drawRoundRect(Color.White.copy(alpha = 0.45f), Offset(0f, y), Size(size.width * bufFrac, h), r)
            if (durationMs > 0) parts.forEach { part ->
                val x0 = (part.startMs.toFloat() / durationMs).coerceIn(0f, 1f) * size.width
                val x1 = (part.endMs.toFloat() / durationMs).coerceIn(0f, 1f) * size.width
                drawRect(part.color, Offset(x0, y), Size((x1 - x0).coerceAtLeast(2f), h))
            }
            drawRoundRect(primary, Offset(0f, y), Size(size.width * frac, h), r)
            // Little gaps where chapters start.
            if (durationMs > 0) marks.drop(1).forEach { at ->
                drawRect(Color.Black.copy(alpha = 0.6f), Offset(at.toFloat() / durationMs * size.width - 1.5f, y), Size(3f, h))
            }
            drawCircle(primary, thumb.toPx(), Offset(size.width * frac, size.height / 2f))
        }
    }
}
