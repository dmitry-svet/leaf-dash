package com.leafdash.poll

import com.leafdash.transport.MockTransport
import com.leafdash.transport.Transport
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LeafPollerTest {

    private fun poller() = LeafPoller(MockTransport(emptyMap()))

    @Test fun fastModeReadsOdometerUntilAnchoredThenEveryFifthCycle() {
        val p = poller()
        assertTrue(p.fastOdoDue(1))        // no anchor yet: every cycle
        assertTrue(p.fastOdoDue(3))
        p.updateDistance(1000.0, 0.0, 1_000L)
        assertFalse(p.fastOdoDue(3))
        assertTrue(p.fastOdoDue(5))
    }

    @Test fun fastModeReadsCellsUntilKnownThenEveryTenthCycle() {
        assertTrue(fastCellsDue(cycle = 7, haveCells = false))   // session started on the load screen
        assertFalse(fastCellsDue(cycle = 7, haveCells = true))
        assertTrue(fastCellsDue(cycle = 10, haveCells = true))
    }

    @Test fun odoTileFollowsBroadcastOdometerAfterTheMeterRead() {
        // load screen fast mode does not read the meter ECU: the tile showed
        // the last meter km frozen while the 0x5C5 odometer moved on
        assertEquals(181655.0, odoTileKm(181651, 1000.0, 1004.0)!!, 1e-9)
        assertEquals(181651.0, odoTileKm(181651, null, 1004.0)!!, 1e-9)
        assertEquals(1004.0, odoTileKm(null, null, 1004.0)!!, 1e-9)
        assertEquals(181651.0, odoTileKm(181651, 1000.0, 1609.0)!!, 1e-9)  // km/mi toggle
        assertEquals(null, odoTileKm(null, null, null))
    }

    @Test fun reconnectAnchorContinuesThePreviousSession() {
        assertEquals(1000.0, bridgeAnchorKm(null, 1000.0, 60_000), 1e-9)       // fresh session
        assertEquals(1000.3, bridgeAnchorKm(1000.3, 1000.0, 60_000), 1e-9)     // no tick in the gap
        assertEquals(1001.5, bridgeAnchorKm(1000.3, 1001.0, 60_000), 1e-9)     // passed a tick: mid-km
        assertEquals(1050.0, bridgeAnchorKm(1000.3, 1050.0, 60_000), 1e-9)     // implausible: plain anchor
        assertEquals(1000.0, bridgeAnchorKm(1003.0, 1000.0, 60_000), 1e-9)     // previous far ahead: plain
        val p = LeafPoller(MockTransport(emptyMap()), seedDistanceKm = 1000.3, seedGapMs = 60_000)
        p.updateDistance(1000.0, 0.0, 1_000L)
        assertEquals(1000.3, p.distanceKm!!, 1e-9)
    }

    @Test fun distanceIsSpeedIntegralScaledByGain() {
        val p = poller()
        var t = 1_000L
        p.updateDistance(1000.0, 90.0, t)  // anchor
        t += 240_000                       // 4 min at 90 km/h = 6 km raw integral
        p.updateDistance(1000.0, 90.0, t)
        // 1000 + 6.0 * gain 1.0 (unseeded); smooth, not clamped to the odometer
        assertEquals(1006.0, p.distanceKm!!, 1e-6)
    }

    /** 5 s cycles at [trueKmh]; the speed frame reads [speedFactor] x true, odometer = floor(true km). */
    private fun drive(p: LeafPoller, km: Double, speedFactor: Double, startKm: Double = 1000.4, withOdo: (Int) -> Boolean = { true }): Double {
        var t = 1_000L
        var trueKm = startKm
        var minStep = 0.0
        var prev: Double? = null
        var i = 0
        while (trueKm < startKm + km) {
            p.updateDistance(if (withOdo(i)) Math.floor(trueKm) else null, 60.0 * speedFactor, t)
            p.distanceKm?.let { d -> prev?.let { minStep = minOf(minStep, d - it) }; prev = d }
            t += 5_000; trueKm += 60.0 * 5 / 3600.0; i++
        }
        return minStep
    }

    @Test fun gainCalibratesFromOdometerTicksWithoutSteppingDistance() {
        val p = poller()
        val minStep = drive(p, 60.0, speedFactor = 1.04)
        assertEquals(1 / 1.04, p.speedGain, 0.005)
        assertEquals(0.0, minStep, 1e-9)               // distance never goes backwards
    }

    @Test fun shortSessionsCalibrateTogether() {
        // users with trips under 16 km never calibrated: gain stayed 1.0 and
        // distance read ~3.6% short. Tick spans now add up across sessions
        var gain = 1.0
        var calib = 0.0 to 0.0
        var start = 1000.4
        repeat(4) {
            val p = LeafPoller(MockTransport(emptyMap()), seedGain = gain,
                seedCalibOdoKm = calib.first, seedCalibRawKm = calib.second)
            drive(p, 7.0, speedFactor = 1.04, startKm = start)
            gain = p.speedGain; calib = p.calibration; start += 7.0
        }
        assertEquals(1 / 1.04, gain, 0.01)
        assertTrue(calib.second > 16.0)
    }

    @Test fun calibrationTotalsHalveSoATireChangeIsLearned() {
        val p = LeafPoller(MockTransport(emptyMap()), seedCalibOdoKm = 400.0, seedCalibRawKm = 400.0)
        drive(p, 3.0, speedFactor = 1.04)
        assertTrue(p.calibration.second < 300.0)
    }

    @Test fun seededGainAppliesFromTheFirstKm() {
        val p = LeafPoller(MockTransport(emptyMap()), seedGain = 1.036)
        var t = 1_000L
        p.updateDistance(1000.0, 60.0, t)
        t += 60_000
        p.updateDistance(1000.0, 60.0, t)              // 1 km raw
        assertEquals(1001.036, p.distanceKm!!, 1e-6)
    }

    @Test fun lateTickAfterOdometerGapDoesNotCalibrate() {
        // load screen fast mode: no odometer reads for minutes, so the tick
        // seen afterwards has unknown timing and must not set the gain
        val p = poller()
        drive(p, 60.0, speedFactor = 1.0) { i -> i < 30 || i % 200 == 0 }
        assertEquals(1.0, p.speedGain, 1e-9)
    }

    @Test fun shortFramesAreNotDecodedAsZero() {
        fun f(id: Int, vararg b: Int) = com.leafdash.can.CanFrame(id, ByteArray(b.size) { b[it].toByte() })
        val p = poller()
        assertEquals(50.0, p.decodeSpeed(f(0x284, 0, 0, 0, 0, 0x13, 0x88))!!, 1e-9)
        assertEquals(null, p.decodeSpeed(f(0x284, 0, 0, 0, 0)))
        assertEquals(null, p.decodeSpeed(f(0x285, 0, 0, 0, 0, 0x13, 0x88)))
        assertEquals(1000.0, p.decodeOdometer(f(0x5C5, 0, 0, 0x03, 0xE8))!!, 1e-9)
        assertEquals(null, p.decodeOdometer(f(0x5C5, 0, 0x01)))
    }

    @Test fun odoTickDoesNotJumpDistance() {
        val p = poller()
        var t = 1_000L
        p.updateDistance(1000.0, 30.0, t)
        t += 48_000                        // 0.4 km raw at 30 km/h
        p.updateDistance(1000.0, 30.0, t)
        val before = p.distanceKm!!
        t += 1_000
        p.updateDistance(1001.0, 30.0, t)  // odo ticks over: no snap/jump
        assertEquals(before + 30.0 * (1_000.0 / 3_600_000.0), p.distanceKm!!, 1e-6)
    }

    @Test fun backwardsOdoReadingRejected() {
        val p = poller()
        var t = 1_000L
        p.updateDistance(1000.0, 60.0, t)
        t += 60_000
        p.updateDistance(1001.0, 60.0, t)  // 1 km driven
        t += 3_000
        p.updateDistance(995.0, 60.0, t)   // corrupt low read
        assertEquals(1001.0, p.odoDisplayKm!!, 1e-6)  // reading dropped
        assertTrue(p.distanceKm!! >= 1001.0)          // no distance dip
    }

    @Test fun persistentOdoShiftReanchors() {
        val p = poller()
        var t = 1_000L
        p.updateDistance(1000.0, 0.0, t)
        repeat(3) { t += 3_000; p.updateDistance(1200.0, 0.0, t) }
        assertEquals(1200.0, p.odoDisplayKm!!, 1e-6)  // accepted after streak
        assertEquals(1200.0, p.distanceKm!!, 1e-6)    // clean re-anchor
    }

    @Test fun unitToggleReanchors() {
        val p = poller()
        p.setUnitsMiles(true)
        var t = 1_000L
        p.updateDistance(1000.0, 0.0, t)   // anchored at 1609.344 km
        p.setUnitsMiles(false)
        t += 3_000
        p.updateDistance(1000.0, 0.0, t)
        assertEquals(1000.0, p.odoDisplayKm!!, 1e-6)
        assertEquals(1000.0, p.distanceKm!!, 1e-6)    // re-anchored to new scale
    }

    @Test(timeout = 10_000) fun watchdogUnsticksHungTransport() {
        val p = LeafPoller(HangingTransport(), active = true, stallTimeoutMs = 300)
        p.runBlocking()                    // must return once watchdog fires
        assertFalse(p.state.value.connected)
    }

    /** Blocks every read until close() — models a hung dongle/BT link. */
    private class HangingTransport : Transport {
        private val closed = CountDownLatch(1)
        override fun open() {}
        override fun write(bytes: ByteArray) {}
        override fun read(buffer: ByteArray, max: Int): Int {
            closed.await()
            return -1
        }
        override fun close() = closed.countDown()
    }

    @Test fun passiveDecodesStreamAndReportsDisconnectAtEnd() {
        val ok = "OK"
        val mock = MockTransport(
            mapOf(
                "ATZ" to ok, "ATE0" to ok, "ATL0" to ok,
                "ATS0" to ok, "ATH1" to ok, "ATSP6" to ok,
                "ATMA" to "55B8AC0\r1DB0C806400",
            )
        )
        val poller = LeafPoller(mock, active = false)
        poller.runBlocking()

        val s = poller.state.value
        assertEquals(55.5, s.leaf.socPercent!!, 1e-9)
        assertEquals(200.0, s.leaf.packVolts!!, 1e-9)
        assertEquals(50.0, s.leaf.packAmps!!, 1e-9)
        assertFalse(s.connected)   // stream ended
    }
}
