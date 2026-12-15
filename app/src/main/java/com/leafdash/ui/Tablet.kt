package com.leafdash.ui

import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density

/**
 * Tablet held in landscape (shortest side >= 600 dp, e.g. a 10" 1280x800
 * tab): the dashboard, load and statistics screens switch to layouts that
 * fill the screen without scrolling. A landscape phone gets only the load
 * screen's tablet layout, scaled down ([TabletScaled]).
 */
@Composable
fun tabletLandscape(): Boolean {
    val c = LocalConfiguration.current
    return c.smallestScreenWidthDp >= 600 && c.orientation == Configuration.ORIENTATION_LANDSCAPE
}

/** Phone held in landscape (not a tablet): gets the tablet layout, scaled by [TabletScaled]. */
@Composable
fun phoneLandscape(): Boolean {
    val c = LocalConfiguration.current
    return c.smallestScreenWidthDp < 600 && c.orientation == Configuration.ORIENTATION_LANDSCAPE
}

/**
 * On a landscape phone, draws [content] at the density of a 600 dp tall
 * screen (the tablet minimum), so a tablet layout fits scaled down instead
 * of overflowing; elsewhere [content] as is.
 */
@Composable
fun TabletScaled(content: @Composable () -> Unit) {
    if (!phoneLandscape()) return content()
    val d = LocalDensity.current
    val s = LocalConfiguration.current.screenHeightDp / 600f
    CompositionLocalProvider(LocalDensity provides Density(d.density * s, d.fontScale)) { content() }
}
