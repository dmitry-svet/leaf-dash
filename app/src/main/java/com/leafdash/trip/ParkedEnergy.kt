package com.leafdash.trip

import com.leafdash.can.LeafState

/**
 * Which part of a per-sample SOC energy delta counts as consumption; shared
 * by the economy windows and the trip log so both follow one rule.
 *
 * Moving: the net delta, regen included. Parked: a rise (SOC jitter, recovery
 * after load, charging) is not negative consumption, but it is remembered as
 * a debt that later parked drain repays first - counting every positive
 * delta and dropping every negative one turned SOC jitter into phantom
 * drain. The debt is capped at [MAX_DEBT_KWH], so a charge does not swallow
 * the idle heater/AC drain that follows it.
 */
internal class ParkedEnergy {
    private var debt = 0.0

    fun reset() {
        debt = 0.0
    }

    /** kWh of [dKwh] (+ = drain) to count for this sample. */
    fun count(dKwh: Double, moving: Boolean): Double {
        if (moving) return dKwh
        val net = dKwh - debt
        if (net > 0) {
            debt = 0.0
            return net
        }
        debt = (-net).coerceAtMost(MAX_DEBT_KWH)
        return 0.0
    }

    companion object {
        const val MAX_DEBT_KWH = 0.05
        const val MOVE_SPEED = 1.0      // km/h; below this (or unknown) = parked

        private const val MIN_PACK_V = 250.0    // plausible pack voltage for SOC energy scaling
        private const val MAX_PACK_V = 410.0

        /**
         * Factor turning a nominal-voltage SOC energy delta into pack V x A
         * energy: live pack voltage / 360; 1 when missing or implausible.
         */
        fun voltScale(packVolts: Double?): Double =
            packVolts?.takeIf { it in MIN_PACK_V..MAX_PACK_V }?.let { it / LeafState.NOMINAL_V } ?: 1.0
    }
}
