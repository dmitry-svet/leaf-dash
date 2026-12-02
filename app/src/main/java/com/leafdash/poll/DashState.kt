package com.leafdash.poll

import com.leafdash.can.LeafState
import com.leafdash.trip.TripWindow

/** Everything the dashboard renders. Immutable snapshot for the UI. */
data class DashState(
    val leaf: LeafState = LeafState(),
    val lastCharge: TripWindow = TripWindow(),
    val carOn: TripWindow = TripWindow(),
    val trip: TripWindow = TripWindow(),
    val lifetime: TripWindow = TripWindow(),
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val connectMsg: String? = null,
    val error: String? = null,
    /** Diagnostic: raw ELM327 response text per polled group (active mode). */
    val raw: Map<String, String> = emptyMap(),
    /** Diagnostic: connection/debug lines (ELM id, protocol, group status). */
    val debug: List<String> = emptyList(),
    /** Smooth session distance in km (odometer-anchored, gain-scaled speed integral). Feeds economy. */
    val odometerKm: Double? = null,
    /** Whether the odometer raw count is in miles (user setting). */
    val odoMiles: Boolean = false,
    /** Odometer converted to km for display. */
    val odoKm: Double? = null,
    /** Smoothed lifetime efficiency (kWh/100 km) for stable range. */
    val avgKwhPer100: Double = 15.0,
    /** Unusable bottom-of-pack energy (kWh, user setting): subtracted from
     *  kWh remaining for range predictions (weak cells cut power early). */
    val reserveKwh: Double = 0.0,
    /** Tire alert threshold, bar (user setting; see can.TireCheck). */
    val tireMinBar: Double = com.leafdash.can.TireCheck.DEFAULT_MIN_BAR,
    /** Energy per load component since the last trip reset. */
    val loadEnergy: com.leafdash.trip.LoadEnergy = com.leafdash.trip.LoadEnergy(),
    /** Last 10 min of load samples (load screen background charts). */
    val loadHistory: List<com.leafdash.can.LoadPoint> = emptyList(),
    /** Poll cycle counter: increments once per fresh set of readings. */
    val cycle: Int = 0,
)
