package com.leafdash.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SwipeTest {
    // thresholds in px: 64 far, 24 short fling at >= 600 px/s
    private fun dir(dx: Float, dy: Float = 0f, vx: Float = 0f) = swipeDir(dx, dy, vx, 64f, 24f, 600f)

    @Test fun longDragSwipes() {
        assertEquals(-1, dir(-70f))
        assertEquals(1, dir(70f))
    }

    @Test fun shortSlowDragDoesNot() = assertEquals(0, dir(-40f, vx = -100f))

    @Test fun shortFlingSwipes() {
        assertEquals(-1, dir(-30f, vx = -900f))
        assertEquals(1, dir(30f, vx = 900f))
    }

    @Test fun flingAgainstTheDragDoesNot() = assertEquals(0, dir(-30f, vx = 900f))

    @Test fun mostlyVerticalDragDoesNot() = assertEquals(0, dir(-100f, dy = 90f))
}
