package com.leafdash.poll

import com.leafdash.can.CanDecoder
import com.leafdash.can.CanFrame
import com.leafdash.can.GroupDecoder
import com.leafdash.can.IsoTp
import com.leafdash.can.VcmDecoder
import com.leafdash.can.LeafState
import com.leafdash.obd.Elm327
import com.leafdash.transport.Transport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Drives one dongle session: open -> init -> (monitor | active poll) -> decode,
 * publishing a [DashState] after every update. Trip/economy tracking lives in
 * the ViewModel (it needs GPS), so this only produces the raw vehicle state.
 *
 * [runBlocking] blocks (the ELM327 reads block), so call it on an IO thread.
 */
class LeafPoller(
    private val transport: Transport,
    /** true = active ISO-TP polling (real Leaf); false = passive monitor (demo). */
    private val active: Boolean = false,
    /** No state progress for this long = hung link; watchdog closes it. */
    private val stallTimeoutMs: Long = 30_000,
    /** Diagnostic CSV logger (one line per active cycle). */
    private val logLine: (String) -> Unit = {},
    /** Speed->distance scale calibrated in earlier sessions (see [speedGain]). */
    seedGain: Double = 1.0,
    /** Odometer / raw speed-integral km summed over earlier sessions' tick spans. */
    seedCalibOdoKm: Double = 0.0,
    seedCalibRawKm: Double = 0.0,
    /** Previous session's last distance and the gap since, to continue after a short dropout. */
    private var seedDistanceKm: Double? = null,
    private val seedGapMs: Long = 0,
) {
    private val elm = Elm327(transport)

    private val _state = MutableStateFlow(DashState(connecting = true))
    val state: StateFlow<DashState> = _state.asStateFlow()

    @Volatile private var running = false
    private var leaf = LeafState()
    private var raw: Map<String, String> = emptyMap()
    private var debug: List<String> = emptyList()

    private var odometerRaw: Double? = null   // raw 5C5 count (km or mi per car)
    internal var odoDisplayKm: Double? = null // odometer in km (unit applied)
        private set
    internal var distanceKm: Double? = null   // smooth session distance (km, for tracker)
        private set
    private var odoAnchorKm: Double? = null
    private var sessionDist = 0.0            // raw speed-integrated distance since anchor
    private var scaledDist = 0.0             // same, each increment x the gain of its time
    private var lastSpeedMs = 0L
    private var lastOdoReadMs = 0L           // previous odometer reading (tick timing)
    /** Speed->distance scale, calibrated from odometer ticks over long spans. */
    @Volatile var speedGain = seedGain.coerceIn(MIN_GAIN, MAX_GAIN)
        private set
    private var calibOdo: Double? = null     // odo km at the last prompt tick (span start)
    private var calibSess = 0.0              // raw sessionDist at that tick
    /** Tick-to-tick spans summed across sessions: (odometer km, raw speed km). */
    @Volatile var calibration = seedCalibOdoKm to seedCalibRawKm
        private set
    private var lastTickOdo = 0.0
    private var odoRejects = 0               // consecutive implausible odo readings
    private var lastUnitsMiles: Boolean? = null
    private var meterAtOdoKm: Double? = null  // 0x5C5 km when the meter was last read
    private var cycle = 0                    // active poll cycles this session
    private var gidsMisses = 0               // consecutive 0x5B3 timeouts
    private val vcmFails = HashMap<Int, Int>() // consecutive failures per VCM DID

    @Volatile private var unitsMiles = false
    fun setUnitsMiles(m: Boolean) { unitsMiles = m }

    /** Load screen open: poll only pack A/V, speed and VCM power values. */
    @Volatile var fastLoad = false

    /** Theme follows headlights: read 0x60D each cycle (every 5th in fast mode). */
    @Volatile var watchLights = false

    @Volatile private var lastProgressMs = 0L

    /** Battery-controller diagnostic groups to poll in active mode. */
    private val activeGroups = listOf("2101", "2102", "2103", "2104", "2105", "2106")
    /** LBC groups that change slowly (2161 = SOH/Hx): every 10th cycle. */
    private val slowGroups = listOf("2161")

    /** LBC (battery) diagnostic response id; odometer broadcast id (car-CAN). */
    private val lbcRxAddr = "7BB"
    private val odoBroadcastId = "5C5"
    private val ambientBroadcastId = "510"
    private val speedBroadcastId = "284"
    private val tireBroadcastId = "385"
    private val gidsBroadcastId = "5B3"
    private val bcmBroadcastId = "60D"

    private fun status(msg: String) {
        lastProgressMs = System.currentTimeMillis()
        _state.value = _state.value.copy(connecting = true, connectMsg = msg)
    }

    fun runBlocking() {
        running = true
        lastProgressMs = System.currentTimeMillis()
        val watchdog = startWatchdog()
        try {
            status("Opening Bluetooth...")
            transport.open()
            status("Bluetooth open")
            if (active) runActive() else runPassive()
            publish(connected = false)
        } catch (e: Exception) {
            _state.value = _state.value.copy(
                connected = false, connecting = false, error = e.message ?: "error",
            )
        } finally {
            runCatching { transport.close() }
            running = false
            watchdog.interrupt()
        }
    }

    /**
     * ELM327 reads block with no timeout (BT sockets can hang silently, and the
     * odometer broadcast stops when the car turns off). If the session makes no
     * progress for [stallTimeoutMs], stop it: closing the transport unblocks the
     * read, runBlocking exits, and the UI auto-reconnect takes over.
     */
    private fun startWatchdog() = Thread {
        try {
            while (running) {
                Thread.sleep((stallTimeoutMs / 4).coerceAtLeast(10))
                if (running && System.currentTimeMillis() - lastProgressMs > stallTimeoutMs) {
                    stop()
                    break
                }
            }
        } catch (_: InterruptedException) {
        }
    }.apply { isDaemon = true; start() }

    /** Passive broadcast monitor (used by the demo transport). */
    private fun runPassive() {
        elm.init()
        elm.startMonitor()
        publish(connected = true)
        while (running) {
            val f = elm.nextFrame() ?: break
            leaf = CanDecoder.apply(leaf, f)
            publish(connected = true)
        }
    }

    /** Active ISO-TP polling of the Leaf battery controller. */
    private fun runActive() {
        elm.initActive { cmd -> status("Init ELM: $cmd") }
        status("Reading battery...")
        while (running) {
            val captured = LinkedHashMap<String, String>()
            val status = ArrayList<String>()
            status.add("ELM: ${elm.elmId.ifBlank { "?" }}")
            status.add("Proto: ${elm.protocol.ifBlank { "?" }}")
            if (fastLoad) {
                fastLoadCycle(captured, status)
                cycle++
                raw = captured
                debug = status
                publish(connected = true)
                continue
            }
            // slow groups every 10th cycle, but 2161 every cycle until its SOH is
            // in (after a reconnect the first reads can fail and the Ah/66
            // estimate would show for ~45 s otherwise)
            val slow = cycle % 10 == 0 || !leaf.sohFromLbc
            for (g in activeGroups + if (slow) slowGroups else emptyList()) {
                if (!running) break
                val text = elm.queryRaw(g)
                captured[g] = text
                val payload = IsoTp.reassemble(text)
                leaf = GroupDecoder.apply(leaf, payload)
                status.add("$g: ${if (payload.isEmpty()) "no data" else "${payload.size}B"}")
            }

            // odometer: broadcast 0x5C5 on car-CAN via hardware filter (LeafSpy way).
            // Read several frames and take the median to reject corrupt BT reads.
            // Raw count may be km or mi depending on the car; unit applied downstream.
            if (running) {
                val median = readOdometer(captured)

                // speed 0x284 -> smooth distance between coarse odometer ticks
                val sf = elm.readBroadcast(speedBroadcastId)
                val speed = decodeSpeed(sf)
                leaf = leaf.copy(speedKmh = speed)
                updateDistance(median, speed, System.currentTimeMillis())
                status.add("odo: ${odoDisplayKm?.let { "%.0f km".format(it) } ?: "no data"}")
                status.add("spd: ${speed?.let { "%.0f km/h".format(it) } ?: "no data"}")

                readAmbient(captured)
                status.add("ext: ${leaf.ambientTempC?.let { "%.0f C".format(it) } ?: "no data"}")

                // 12V battery: the ELM327 measures OBD pin 16 directly (ATRV)
                val rv = elm.queryRaw("ATRV").trim()          // e.g. "12.4V"
                rv.removeSuffix("V").toDoubleOrNull()?.let { v ->
                    if (v in 5.0..20.0) leaf = leaf.copy(aux12V = v)
                }
                status.add("12V: ${leaf.aux12V?.let { "%.1f V".format(it) } ?: "no data"}")

                if (watchLights) readBcm(captured)

                // broadcasts that may not exist on every car: timed reads, every
                // 5th cycle. Gids 0x5B3 comes and goes on this car (LeafSpy sees
                // it only sometimes, often after a reconnect), so after 3 misses
                // keep trying at a slower rate instead of giving up
                if (cycle % 5 == 0) {
                    readTires()
                    readGids(captured)
                }
                status.add("tires: ${leaf.tiresPsi.joinToString("/") { it?.let { p -> "%.1f".format(p) } ?: "-" }.ifEmpty { "no data" }}")
                status.add("gids: ${leaf.gids ?: "no data"}")

                pollVcm(captured)
                pollMeter(captured)
                status.add("meter odo: ${leaf.meterOdoKm?.let { "$it km" } ?: "no data"}")
                status.add("VIN: ${leaf.vin ?: "no data"}")
                status.add("gear: ${leaf.gear ?: "-"}  motor: ${leaf.motorPowerW ?: "-"} W  QC/L1L2: ${leaf.qcCount ?: "-"}/${leaf.l1l2Count ?: "-"}")

                // diagnostic CSV: t,odoRaw,odoKm,spd,b6(counter),sessDist,dist
                // + energy fields (soc,gids,ah,packV,packA,kwh,batC) for economy
                // debugging; energy values use Double.toString (locale-safe)
                logLine(
                    "${System.currentTimeMillis()},${odometerRaw ?: ""}," +
                        "${odoDisplayKm ?: ""},${speed ?: ""},${sf?.u(6) ?: ""}," +
                        "${"%.3f".format(sessionDist)},${distanceKm?.let { "%.3f".format(it) } ?: ""}," +
                        "${leaf.socPercent ?: ""},${leaf.gids ?: ""},${leaf.ahCapacity ?: ""}," +
                        "${leaf.packVolts ?: ""},${leaf.packAmps ?: ""},${leaf.kwhFromSoc ?: ""}," +
                        "${leaf.batteryTempsC.firstOrNull() ?: ""}," +
                        "${leaf.cellMinV ?: ""},${leaf.cellMaxV ?: ""}," +
                        // raw replies for decodes not yet verified on the car
                        "${captured["2106"].orEmpty().replace(Regex("\\s+"), "|")}," +
                        "${captured["gids $gidsBroadcastId"].orEmpty()}",
                )

                elm.setRxAddr(lbcRxAddr)   // restore filter for battery polling
            }

            cycle++
            raw = captured
            debug = status
            publish(connected = true)
            Thread.sleep(500)
        }
    }

    /**
     * Load screen cycle: pack A/V (LBC 2101), speed and the VCM power DIDs
     * only, no sleep - about a second per sample instead of ~5. A/C / heater
     * estimates, 12V, battery temps (2104), ambient and gids every 5th cycle, tires
     * every 25th; odometer until anchored, then every 5th; cells (2102) until
     * known, then every 10th. Distance keeps integrating speed and 2101 still
     * carries SOC.
     */
    private fun fastLoadCycle(captured: MutableMap<String, String>, status: MutableList<String>) {
        val text = elm.queryRaw("2101")
        captured["2101"] = text
        leaf = GroupDecoder.apply(leaf, IsoTp.reassemble(text))
        // battery temps (LBC, same addressing as 2101: before the broadcast reads)
        if (cycle % 5 == 0 && running) {
            val t = elm.queryRaw("2104")
            captured["2104"] = t
            leaf = GroupDecoder.apply(leaf, IsoTp.reassemble(t))
        }
        // cell voltages: the trip log's cell min V / max spread (a session
        // started on this screen had none)
        if (fastCellsDue(cycle, leaf.cellMinV != null) && running) {
            val t = elm.queryRaw("2102")
            captured["2102"] = t
            leaf = GroupDecoder.apply(leaf, IsoTp.reassemble(t))
        }
        if (!running) return
        // odometer: needed to anchor the session distance (no anchor = no
        // distance or SOC energy for the economy windows), then every 5th cycle
        val odo = if (fastOdoDue(cycle) && running) readOdometer(captured) else null
        val sf = elm.readBroadcast(speedBroadcastId)
        val speed = decodeSpeed(sf)
        leaf = leaf.copy(speedKmh = speed)
        updateDistance(odo, speed, System.currentTimeMillis())
        val slow = cycle % 5 == 0
        if (slow && running) {
            elm.queryRaw("ATRV").trim().removeSuffix("V").toDoubleOrNull()?.let { v ->
                if (v in 5.0..20.0) leaf = leaf.copy(aux12V = v)
            }
        }
        if (slow && watchLights && running) readBcm(captured)
        // values the load screen uses that only the normal cycle read: a session
        // started on this screen had none of them (tire alert, ambient for the
        // climate split fallback; battery temp above)
        if (slow && running) readAmbient(captured)
        if (slow && running) readGids(captured)     // remaining kWh / range
        if (cycle % 25 == 0 && running) readTires()
        elm.useEcu("797", "79A")
        queryVcm(captured, if (slow) VcmDecoder.LOAD_FAST + VcmDecoder.LOAD_SLOW else VcmDecoder.LOAD_FAST)
        elm.useEcu("79B", lbcRxAddr)
        status.add("fast mode: pack A/V, speed, VCM power")
    }

    /**
     * VCM (0x797 -> 0x79A) UDS reads: live values every cycle, counters and
     * charge state every 10th, VIN once. A DID that fails 3 times in a row is
     * skipped for the rest of the session (unsupported DIDs cost a timeout
     * each). Restores LBC addressing at the end.
     */
    private fun pollVcm(captured: MutableMap<String, String>) {
        if (!running) return
        elm.useEcu("797", "79A")
        if (leaf.vin == null && (vcmFails[VIN_DID] ?: 0) < 3) {
            val text = elm.queryRaw("2181")
            captured["vin"] = text
            val v = VcmDecoder.vin(IsoTp.reassemble(text))
            if (v == null) vcmFails[VIN_DID] = (vcmFails[VIN_DID] ?: 0) + 1
            else leaf = leaf.copy(vin = v)
        }
        queryVcm(captured, if (cycle % 10 == 0) VcmDecoder.FAST + VcmDecoder.SLOW else VcmDecoder.FAST)
        elm.useEcu("79B", lbcRxAddr)
    }

    /** Read [dids] from the VCM (addressing already set); skips DIDs failed 3 times. */
    private fun queryVcm(captured: MutableMap<String, String>, dids: List<Int>) {
        for (did in dids) {
            if (!running) break
            if ((vcmFails[did] ?: 0) >= 3) continue
            val text = elm.queryRaw("22%04X".format(did))
            captured["vcm %04X".format(did)] = text
            val p = IsoTp.reassemble(text)
            if (p.isNotEmpty() && (p[0].toInt() and 0xFF) == 0x62) {
                vcmFails[did] = 0
                leaf = VcmDecoder.apply(leaf, did, p)
            } else {
                vcmFails[did] = (vcmFails[did] ?: 0) + 1
            }
        }
    }

    /**
     * Meter ECU (0x743 -> 0x763) group 1: odometer in km as the dash shows
     * it. Needs flow control block size 1, and the km count lies past the
     * declared ISO-TP length (reassemble without trimming). Skipped for the
     * session after 3 failures.
     */
    private fun pollMeter(captured: MutableMap<String, String>) {
        if (!running || (vcmFails[METER_KEY] ?: 0) >= 3) return
        elm.useEcu("743", "763", fcsd = "300100")
        val text = elm.queryRaw("2101")
        captured["meter 2101"] = text
        val km = GroupDecoder.meterOdometerKm(IsoTp.reassemble(text, trim = false))
        if (km == null) vcmFails[METER_KEY] = (vcmFails[METER_KEY] ?: 0) + 1
        else { vcmFails[METER_KEY] = 0; leaf = leaf.copy(meterOdoKm = km); meterAtOdoKm = odoDisplayKm }
        elm.useEcu("79B", lbcRxAddr)
    }

    /**
     * Fold one odometer reading + speed sample into the smooth session distance.
     *
     * Distance is the speed integral (smooth), each increment scaled by the
     * [speedGain] of its time. The gain is self-calibrated from odometer
     * tick-to-tick spans (0x284 reads ~3.6% under the odometer on this car)
     * and never applied backwards, so a recalibration cannot step the
     * distance. A tick first seen after a gap in odometer reads (load screen
     * fast mode) has unknown timing and is not used for calibration.
     * The truncated odometer is NOT used as a hard bound —
     * doing so froze the estimate for most of each mile then jumped at the tick,
     * because the anchor lands mid-mile. Corrupt/backwards odometer reads are
     * dropped unless they persist ([ODO_REJECT_LIMIT] in a row = a real jump,
     * re-anchor). A unit toggle re-anchors too.
     */
    /** Fast mode reads the odometer every cycle until the session is anchored, then every 5th. */
    internal fun fastOdoDue(cycle: Int): Boolean = odometerRaw == null || cycle % 5 == 0

    /** Ambient/outside temp: broadcast 0x510 byte7, C = b7*0.5 - 40. */
    private fun readAmbient(captured: MutableMap<String, String>) {
        val af = elm.readBroadcast(ambientBroadcastId) ?: return
        captured["ext $ambientBroadcastId"] = af.data.joinToString("") { b -> "%02X".format(b) }
        val b7 = af.u(7)
        if (b7 != 0xFF) {
            val c = b7 * 0.5 - 40.0
            if (c in -50.0..90.0) leaf = leaf.copy(ambientTempC = c)
        }
    }

    /**
     * Gids 0x5B3 (call every 5th cycle): comes and goes on this car (LeafSpy
     * sees it only sometimes, often after a reconnect), so after 3 misses
     * keep trying at a slower rate (every 20th cycle) instead of giving up.
     */
    private fun readGids(captured: MutableMap<String, String>) {
        if (gidsMisses >= 3 && cycle % 20 != 0) return
        val g = elm.readBroadcastTimed(gidsBroadcastId, BROADCAST_TIMEOUT_MS)
        captured["gids $gidsBroadcastId"] = g?.data?.joinToString("") { "%02X".format(it) } ?: "(none)"
        val gids = g?.let { CanDecoder.gids5b3(it) }
        if (gids == null) gidsMisses++ else { gidsMisses = 0; leaf = leaf.copy(gids = gids) }
    }

    /** TPMS broadcast 0x385 (may not exist on every car: timed read). */
    private fun readTires() {
        elm.readBroadcastTimed(tireBroadcastId, BROADCAST_TIMEOUT_MS)?.let {
            leaf = leaf.copy(tiresPsi = CanDecoder.tires(it))
        }
    }

    /** Median of 3 frames of broadcast 0x5C5 (rejects corrupt BT reads), or null. */
    private fun readOdometer(captured: MutableMap<String, String>): Double? {
        val frames = elm.readBroadcastN(odoBroadcastId, 3)
        frames.lastOrNull()?.let {
            captured["odo $odoBroadcastId"] = "%03X".format(it.id) +
                it.data.joinToString("") { b -> "%02X".format(b) }
        }
        val readings = frames.mapNotNull { decodeOdometer(it) }.sorted()
        return if (readings.isEmpty()) null else readings[readings.size / 2]
    }

    internal fun updateDistance(reading: Double?, speedKmh: Double?, nowMs: Long) {
        val promptRead = reading != null && lastOdoReadMs > 0 && nowMs - lastOdoReadMs <= MAX_TICK_LATE_MS
        if (reading != null) lastOdoReadMs = nowMs
        if (reading != null) {
            val cur = odometerRaw
            if (cur == null || (reading - cur) in 0.0..MAX_ODO_STEP) {
                odometerRaw = reading
                odoRejects = 0
            } else if (++odoRejects >= ODO_REJECT_LIMIT) {
                odometerRaw = reading
                odoAnchorKm = null
                odoRejects = 0
            }
        }
        val um = unitsMiles
        if (um != lastUnitsMiles) {
            lastUnitsMiles = um
            odoAnchorKm = null
        }
        val odoKmConv = odometerRaw?.let { if (um) it * MI_TO_KM else it }
        odoDisplayKm = odoKmConv

        if (speedKmh != null) {
            if (lastSpeedMs > 0) {
                val dtH = (nowMs - lastSpeedMs) / 3_600_000.0
                if (dtH in 0.0..0.1) {
                    sessionDist += speedKmh * dtH
                    scaledDist += speedKmh * dtH * speedGain
                }
            }
            lastSpeedMs = nowMs
        }
        if (odoKmConv != null) {
            if (odoAnchorKm == null) {
                odoAnchorKm = bridgeAnchorKm(seedDistanceKm, odoKmConv, seedGapMs)
                seedDistanceKm = null    // only the session's first anchor continues
                sessionDist = 0.0; scaledDist = 0.0
                calibOdo = null; calibSess = 0.0; lastTickOdo = odoKmConv
            }
            // recalibrate gain only when the odometer ticks (stable between ticks);
            // measure from the first tick so the mid-mile anchor offset is excluded
            if (odoKmConv > lastTickOdo + 1e-6) {
                val c0 = calibOdo
                if (!promptRead) {
                    // tick happened somewhere in an odometer read gap
                } else {
                    val oSpan = c0?.let { odoKmConv - it } ?: 0.0
                    val rSpan = sessionDist - calibSess
                    // a span far off the raw distance = an accepted corrupt read
                    if (c0 != null && Math.abs(oSpan - rSpan) <= 1.0 + (MAX_GAIN - 1) * rSpan) {
                        // spans add up across sessions (short trips never reached
                        // 16 km in one); halved past CALIB_MAX_KM so a tire
                        // change is learned. Gain only once the total is long:
                        // the odometer is integer km/mi
                        var (o, r) = calibration
                        o += oSpan; r += rSpan
                        if (r > CALIB_MAX_KM) { o /= 2; r /= 2 }
                        calibration = o to r
                        if (r > CALIB_MIN_KM) speedGain = (o / r).coerceIn(MIN_GAIN, MAX_GAIN)
                    }
                    calibOdo = odoKmConv; calibSess = sessionDist
                }
                lastTickOdo = odoKmConv
            }
            distanceKm = odoAnchorKm!! + scaledDist
        }
    }

    /** BCM 0x60D: the low-beam bit. */
    private fun readBcm(captured: MutableMap<String, String>) {
        val bf = elm.readBroadcastTimed(bcmBroadcastId, BROADCAST_TIMEOUT_MS)
        leaf = leaf.copy(headlightsOn = bf?.let { CanDecoder.headlights(it) })
        bf?.let { captured["bcm $bcmBroadcastId"] = it.data.joinToString("") { b -> "%02X".format(b) } }
    }

    /** Speed km/h from broadcast 0x284: (B4<<8 | B5) / 100. Short frame = corrupt read. */
    internal fun decodeSpeed(f: CanFrame?): Double? {
        if (f == null || f.id != 0x284 || f.data.size < 6) return null
        return (((f.u(4) shl 8) or f.u(5)) / 100.0).takeIf { it in 0.0..300.0 }
    }

    /** Decode odometer km from broadcast 0x5C5: (B1<<16 | B2<<8 | B3). */
    internal fun decodeOdometer(f: CanFrame?): Double? {
        if (f == null || f.id != 0x5C5 || f.data.size < 4) return null
        val km = (f.u(1) shl 16) or (f.u(2) shl 8) or f.u(3)
        return km.toDouble().takeIf { it in 1.0..2_000_000.0 }
    }

    fun stop() {
        running = false
        runCatching { transport.close() }   // unblock the read
    }

    private fun publish(connected: Boolean) {
        lastProgressMs = System.currentTimeMillis()
        _state.value = DashState(
            leaf = leaf,
            connected = connected,
            connecting = false,
            raw = raw,
            debug = debug,
            odometerKm = distanceKm,   // smooth session distance -> tracker
            // Odo tile / logs: the meter's own km when read, else 0x5C5 converted
            odoKm = odoTileKm(leaf.meterOdoKm, meterAtOdoKm, odoDisplayKm),
            cycle = cycle,
        )
    }

    private companion object {
        const val MI_TO_KM = 1.609344
        // raw counter units per poll cycle beyond this = corrupt read (a cycle
        // is seconds; even 250 km/h moves it by ~1)
        const val MAX_ODO_STEP = 10.0
        const val ODO_REJECT_LIMIT = 3  // this many in a row = counter really moved
        const val CALIB_MIN_KM = 16.0   // calibrate gain only past this raw distance
        const val CALIB_MAX_KM = 300.0  // summed spans beyond this are halved
        const val MIN_GAIN = 0.85
        const val MAX_GAIN = 1.15
        const val MAX_TICK_LATE_MS = 15_000L  // odometer read gap beyond this = tick timing unknown
        const val BROADCAST_TIMEOUT_MS = 1500L
        const val VIN_DID = -1          // vcmFails key for the VIN request
        const val METER_KEY = -2        // vcmFails key for the meter odometer
    }
}

/**
 * Odo tile / log km: the meter's own km (as the dash shows it) plus what the
 * 0x5C5 odometer moved since that meter read (the load screen fast cycle
 * does not read the meter), else 0x5C5 converted. A move outside 0..500 km
 * (km/mi toggle re-converts 0x5C5) is ignored until the next meter read.
 */
internal fun odoTileKm(meterKm: Int?, meterAtOdoKm: Double?, odoKm: Double?): Double? {
    if (meterKm == null) return odoKm
    val moved = if (meterAtOdoKm != null && odoKm != null) odoKm - meterAtOdoKm else 0.0
    return meterKm + if (moved in 0.0..500.0) moved else 0.0
}

/** Load screen fast mode reads cell voltages (2102) until known, then every 10th cycle. */
internal fun fastCellsDue(cycle: Int, haveCells: Boolean): Boolean = !haveCells || cycle % 10 == 0

/** Max km a car can move in a link gap of [gapMs] (130 km/h + a 1 km odometer tick). */
fun bridgeMaxKm(gapMs: Long): Double = gapMs / 3_600_000.0 * 130.0 + 1.0

/**
 * First anchor of a session after a short dropout: continue the previous
 * session's distance [prevKm] when the odometer [odoKm] has not ticked past
 * it, mid-km of the new tick when it has (the truncated odometer is up to
 * 1 km behind), a plain anchor when the move does not fit the gap.
 */
internal fun bridgeAnchorKm(prevKm: Double?, odoKm: Double, gapMs: Long): Double {
    if (prevKm == null) return odoKm
    val max = bridgeMaxKm(gapMs)
    return when {
        odoKm < prevKm - 1.0 || odoKm > prevKm + max -> odoKm
        odoKm <= prevKm -> prevKm
        else -> maxOf(odoKm, minOf(odoKm + 0.5, prevKm + max))
    }
}
