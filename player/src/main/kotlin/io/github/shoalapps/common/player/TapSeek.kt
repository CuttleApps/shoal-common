package io.github.shoalapps.common.player

/**
 * Double-tapping to seek, and tapping on to go further: after the first two taps, each one more on
 * the same side is another step, as long as they keep coming.
 */
class TapSeek(private val windowMs: Long = 900) {
    private var left = false
    private var lastMs = Long.MIN_VALUE / 2
    /** Steps gone so far in one direction. */
    var steps = 0
        private set

    private fun going(left: Boolean, nowMs: Long) = steps > 0 && left == this.left && nowMs - lastMs <= windowMs

    /** Two taps close together. Returns the steps to go now: two once it's under way. */
    fun doubleTap(left: Boolean, nowMs: Long): Int = step(left, nowMs, if (going(left, nowMs)) 2 else 1)

    /** One tap. Returns the steps to go now, or 0 if it's an ordinary tap. */
    fun tap(left: Boolean, nowMs: Long): Int = if (going(left, nowMs)) step(left, nowMs, 1) else 0

    private fun step(left: Boolean, nowMs: Long, by: Int): Int {
        steps = if (going(left, nowMs)) steps + by else by
        this.left = left
        lastMs = nowMs
        return by
    }
}

/** "4:05", or "1:04:05" from an hour. */
fun clockTime(ms: Long): String {
    val s = ms.coerceAtLeast(0) / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}
