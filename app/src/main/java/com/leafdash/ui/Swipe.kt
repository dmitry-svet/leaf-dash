package com.leafdash.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.sign

/**
 * Screen-change swipe: -1 left, 1 right, 0 none. Mostly horizontal (dx at
 * least 1.5x dy) and either [farPx] long or a [flingPx]+ flick at
 * [flingVelPx]/s or faster in the same direction.
 */
internal fun swipeDir(dx: Float, dy: Float, velocityX: Float, farPx: Float, flingPx: Float, flingVelPx: Float): Int {
    if (abs(dx) < 1.5f * abs(dy)) return 0
    val far = abs(dx) >= farPx ||
        (abs(dx) >= flingPx && abs(velocityX) >= flingVelPx && sign(velocityX) == sign(dx))
    return if (!far) 0 else if (dx < 0) -1 else 1
}

/**
 * Swipe left / right anywhere on the screen. Watches the pointer in the
 * Initial pass without consuming it, so a swipe that starts on a button,
 * card or inside a vertical scroll still counts and those keep working.
 * Two-finger gestures are ignored.
 */
fun Modifier.swipeNav(onLeft: (() -> Unit)? = null, onRight: (() -> Unit)? = null): Modifier = composed {
    val left by rememberUpdatedState(onLeft)
    val right by rememberUpdatedState(onRight)
    pointerInput(Unit) {
        val far = 64.dp.toPx()
        val fling = 24.dp.toPx()
        val flingVel = 600.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val vt = VelocityTracker()
            vt.addPosition(down.uptimeMillis, down.position)
            var end = down.position
            var multi = false
            while (true) {
                val ev = awaitPointerEvent(PointerEventPass.Initial)
                if (ev.changes.size > 1) multi = true
                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                vt.addPosition(c.uptimeMillis, c.position)
                end = c.position
                if (!c.pressed) break
            }
            if (multi) return@awaitEachGesture
            val d = end - down.position
            when (swipeDir(d.x, d.y, vt.calculateVelocity().x, far, fling, flingVel)) {
                -1 -> left?.invoke()
                1 -> right?.invoke()
            }
        }
    }
}
