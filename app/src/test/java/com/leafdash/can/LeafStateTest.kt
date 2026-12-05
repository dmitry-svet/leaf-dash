package com.leafdash.can

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LeafStateTest {

    @Test fun kwhFromSocNeedsSocAndAh() {
        assertNull(LeafState(gids = 150).kwhFromSoc)
        assertNull(LeafState(socPercent = 80.0, gids = 150).kwhFromSoc)
        assertEquals(12.96, LeafState(socPercent = 80.0, ahCapacity = 45.0).kwhFromSoc!!, 1e-9)
    }

    @Test fun kwhRemainingIsGidsLikeLeafSpy() {
        assertEquals(11.625, LeafState(gids = 150).kwhRemaining!!, 1e-9)
        // gids win over the SOC estimate (~1-2 kWh higher: energy the car won't release)
        assertEquals(1.0075, LeafState(socPercent = 15.5, ahCapacity = 43.0, gids = 13).kwhRemaining!!, 1e-9)
    }

    @Test fun kwhRemainingWithoutGidsUsesMeanVoltageOfTheRestOfTheDischarge() {
        // Ah left x mean pack V from here to empty (V = 354.5 + 0.397 x SOC)
        // minus the 1.8 kWh the car won't release (gids floor), never below 0
        val full = LeafState(socPercent = 100.0, ahCapacity = 45.0)
        assertEquals(45.0 * (354.5 + 0.397 * 50) / 1000 - 1.8, full.kwhRemaining!!, 1e-9)
        val low = LeafState(socPercent = 20.0, ahCapacity = 45.0)
        assertEquals(9.0 * (354.5 + 0.397 * 10) / 1000 - 1.8, low.kwhRemaining!!, 1e-9)
        assertEquals(0.0, LeafState(socPercent = 3.0, ahCapacity = 45.0).kwhRemaining!!, 1e-9)
        // accounting value stays at the nominal 360 V
        assertEquals(16.2, full.kwhFromSoc!!, 1e-9)
    }
}
