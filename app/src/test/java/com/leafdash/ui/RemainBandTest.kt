package com.leafdash.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class RemainBandTest {
    @Test fun lowRemainingIsPinkThenRed() {
        assertEquals(RemainBand.OK, remainBand(null))
        assertEquals(RemainBand.OK, remainBand(5.1))
        assertEquals(RemainBand.LOW, remainBand(5.0))
        assertEquals(RemainBand.LOW, remainBand(3.1))
        assertEquals(RemainBand.CRITICAL, remainBand(3.0))
        assertEquals(RemainBand.CRITICAL, remainBand(0.0))
    }
}
