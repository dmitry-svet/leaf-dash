package com.leafdash.trip

import kotlin.math.abs
import kotlin.math.exp

/** One economy window: accumulated app-tracked distance and net energy. */
data class TripWindow(var km: Double = 0.0, var kwh: Double = 0.0) {
    /** Net consumption, kWh per 100 km. Null until enough distance driven. */
    val kwhPer100: Double?
        get() = if (km > MIN_KM) kwh / km * 100.0 else null

    fun add(dKm: Double, dKwh: Double) {
        km += dKm
        kwh += dKwh
    }

    fun reset() {
        km = 0.0
        kwh = 0.0
    }

    private companion object {
        const val MIN_KM = 0.05
    }
}

/** Persistable state. All distances are app-tracked accumulations. */
data class TripSnapshot(
    val lcKm: Double = 0.0,
    val lcKwh: Double = 0.0,
    val tripKm: Double = 0.0,
    val tripKwh: Double = 0.0,
    val lifetimeKm: Double = 0.0,
    val lifetimeKwh: Double = 0.0,
    val chargeMinSoc: Double? = null,
    val emaEff: Double = 15.0,
    /** Energy per load component (traction, regen, climate, other) during the trip window. */
    val loadEnergy: LoadEnergy = LoadEnergy(),
)

/**
 * Accumulates the economy windows from app-tracked samples only.
 *
 * Every window sums per-sample distance and energy increments while the app is
 * connected — driving with the app disconnected (and the odometer jump seen on
 * reconnect) is never counted, because each session rebaselines and only sane
 * per-sample deltas are added. Energy: net while moving; parked, drain counts
 * and rises (charging, SOC jitter) do not go negative - see [ParkedEnergy].
 *
 *  - lastCharge : reset when a charge is detected (SOC climbs >=5% above low)
 *  - carOn      : reset at the start of each session
 *  - trip       : reset manually by the user
 *  - lifetime   : never reset
 */
class TripTracker(snapshot: TripSnapshot = TripSnapshot()) {

    val lastCharge = TripWindow(snapshot.lcKm, snapshot.lcKwh)
    val carOn = TripWindow()
    val trip = TripWindow(snapshot.tripKm, snapshot.tripKwh)
    val lifetime = TripWindow(snapshot.lifetimeKm, snapshot.lifetimeKwh)
    private val windows = listOf(lastCharge, carOn, trip, lifetime)

    private var prevOdo: Double? = null
    private var prevKwh: Double? = null
    private var badOdoStreak = 0
    private var bridgeMaxKm: Double? = null  // set by a bridged rebaseline until the next sample
    private var chargeMinSoc: Double? = snapshot.chargeMinSoc
    private val parked = ParkedEnergy()

    /** Energy per load component since the last trip reset. */
    var loadEnergy: LoadEnergy = snapshot.loadEnergy
        private set
    private var prevPowerMs: Long? = null

    /** Smoothed lifetime efficiency, kWh/100 km. */
    var avgKwhPer100: Double = snapshot.emaEff
        private set

    /** New car-on cycle: reset the carOn window and rebaseline. */
    fun onSessionStart() {
        carOn.reset()
        rebaseline()
    }

    /**
     * Link reconnect within the same car-on cycle (BT dropout at a traffic
     * light etc.), keeping carOn. Without [bridgeMaxKm] the gap isn't counted.
     * With it (short dropout) the baselines are kept, so the gap's distance
     * and SOC drop count, if the first new sample moved 0..[bridgeMaxKm] km;
     * otherwise that sample rebaselines.
     */
    fun rebaseline(bridgeMaxKm: Double? = null) {
        prevPowerMs = null
        this.bridgeMaxKm = bridgeMaxKm
        if (bridgeMaxKm != null) return
        prevOdo = null
        prevKwh = null
        parked.reset()
    }

    fun resetTrip() {
        trip.reset()
        loadEnergy = LoadEnergy()
    }

    /**
     * One load sample: each component's power times the time since the
     * previous sample adds to [loadEnergy] (motor split into traction and
     * regen by sign). Gaps over [MAX_POWER_GAP_MS] (stalled link) are not
     * counted.
     */
    fun onLoad(load: com.leafdash.can.Load, nowMs: Long) {
        val prev = prevPowerMs
        prevPowerMs = nowMs
        if (prev == null || nowMs <= prev || nowMs - prev > MAX_POWER_GAP_MS) return
        val h = (nowMs - prev) / 3_600_000.0
        val m = load.motorKw ?: 0.0
        val e = loadEnergy
        // aux + other = the pack power the motor and climate do not explain,
        // not floored like the live gauge (VCM motor power read after pack A
        // can exceed it), so the components sum to the battery energy
        val bat = load.batteryKw
        val rest = if (bat != null && load.motorKw != null) bat - m - (load.climateKw ?: 0.0)
            else (load.auxKw ?: 0.0) + (load.otherKw ?: 0.0)
        loadEnergy = e.copy(
            tractionKwh = e.tractionKwh + m.coerceAtLeast(0.0) * h,
            regenKwh = e.regenKwh + (-m).coerceAtLeast(0.0) * h,
            climateKwh = e.climateKwh + (load.climateKw ?: 0.0) * h,
            otherKwh = e.otherKwh + rest * h,
            batteryKwh = e.batteryKwh + (load.batteryKw ?: 0.0) * h,
        )
    }

    /**
     * [kwh] must come from one estimator only (SOC-based, `LeafState.kwhFromSoc`,
     * which uses the nominal 360 V). Each delta is scaled by the live pack
     * voltage [packVolts] / 360, so energy matches pack V x A (a full pack at
     * ~390 V gives ~8% more per % SOC than nominal). Missing or implausible
     * voltage keeps the nominal value.
     */
    fun onSample(kwh: Double?, cumKm: Double, soc: Double?, speedKmh: Double? = null, packVolts: Double? = null) {
        val pOdo = prevOdo
        val pKwh = prevKwh
        val bridge = bridgeMaxKm
        bridgeMaxKm = null
        if (bridge != null && pOdo != null && (cumKm - pOdo) !in 0.0..bridge) {
            prevOdo = cumKm       // not the same drive: drop the bridge
            prevKwh = kwh
            parked.reset()
            return
        }
        if (pOdo == null) {
            prevOdo = cumKm
        } else {
            val dKm = cumKm - pOdo
            if (dKm in 0.0..MAX_JUMP) {          // sane, connected movement
                prevOdo = cumKm
                badOdoStreak = 0
                // distance counts only together with an energy delta: after a
                // reconnect SOC arrives a few cycles after the odometer
                if (pKwh != null && kwh != null) for (w in windows) w.km += dKm
                val moving = speedKmh != null && speedKmh >= ParkedEnergy.MOVE_SPEED
                if (pKwh != null && kwh != null) {
                    val dKwh = (pKwh - kwh) * ParkedEnergy.voltScale(packVolts)
                    if (abs(pKwh - kwh) < MAX_KWH_STEP) {
                        // moving: net drain incl. regen. Parked: drain net of
                        // earlier rises (see ParkedEnergy)
                        val counted = parked.count(dKwh, moving)
                        for (w in windows) w.kwh += counted
                        if (moving && dKm >= 0.005) {
                            // not clipped per sample: f ~ dKm / EMA_LEN_KM, so this is
                            // a distance-weighted mean and clipping acceleration/regen
                            // samples biased it (read ~18% low in stop-and-go)
                            val instEff = dKwh / dKm * 100.0
                            val f = 1.0 - exp(-dKm / EMA_LEN_KM)
                            avgKwhPer100 = (avgKwhPer100 + f * (instEff - avgKwhPer100)).coerceIn(5.0, 60.0)
                        }
                    }
                }
            } else if (++badOdoStreak >= BAD_ODO_LIMIT) {
                // out-of-range deltas persisting means the distance source really
                // moved (e.g. re-anchor after a unit toggle) - rebaseline without
                // counting the gap. A single one is a corrupt read: keep the
                // baseline so the distance around it isn't lost.
                prevOdo = cumKm
                badOdoStreak = 0
            }
        }
        if (kwh != null) prevKwh = kwh

        // charge detection: SOC rising well above its trough means a charge
        if (soc != null) {
            val m = chargeMinSoc
            if (m == null || soc < m) {
                chargeMinSoc = soc
            } else if (soc > m + CHARGE_SOC_RISE) {
                lastCharge.reset()
                chargeMinSoc = soc
            }
        }
    }

    fun snapshot() = TripSnapshot(
        lcKm = lastCharge.km,
        lcKwh = lastCharge.kwh,
        tripKm = trip.km,
        tripKwh = trip.kwh,
        lifetimeKm = lifetime.km,
        lifetimeKwh = lifetime.kwh,
        chargeMinSoc = chargeMinSoc,
        emaEff = avgKwhPer100,
        loadEnergy = loadEnergy,
    )

    private companion object {
        const val MAX_KWH_STEP = 3.0    // kWh/sample beyond this = corrupt, skip
        // off-app gaps are excluded by the per-session rebaseline (prevOdo reset),
        // so this only guards corrupt single reads - allow within-session catch-up
        const val MAX_JUMP = 200.0      // km/sample beyond this = corrupt, skip
        const val BAD_ODO_LIMIT = 2     // consecutive bad deltas before rebaseline
        const val CHARGE_SOC_RISE = 5.0 // % SOC rise above trough = charged
        const val EMA_LEN_KM = 8.0      // smoothing length for lifetime efficiency
        const val MAX_POWER_GAP_MS = 30_000L  // longer between load samples = stalled link
    }
}
