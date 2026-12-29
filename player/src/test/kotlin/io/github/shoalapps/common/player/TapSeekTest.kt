package io.github.shoalapps.common.player

import org.junit.Assert.assertEquals
import org.junit.Test

class TapSeekTest {
    @Test fun tappingOnSeeksFurther() {
        val seek = TapSeek(windowMs = 900)
        assertEquals("an ordinary tap", 0, seek.tap(left = false, nowMs = 0))
        assertEquals(1, seek.doubleTap(left = false, nowMs = 1_000))
        assertEquals("a third tap", 1, seek.tap(left = false, nowMs = 1_600))
        assertEquals("two more, quickly", 2, seek.doubleTap(left = false, nowMs = 2_000))
        assertEquals(4, seek.steps)
        assertEquals("the other side starts again", 1, seek.doubleTap(left = true, nowMs = 2_300))
        assertEquals(1, seek.steps)
        assertEquals("too late", 0, seek.tap(left = true, nowMs = 5_000))
    }
}
