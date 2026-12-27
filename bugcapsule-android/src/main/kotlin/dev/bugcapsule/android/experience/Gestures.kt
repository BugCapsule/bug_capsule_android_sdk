package dev.bugcapsule.android.experience

import kotlin.math.abs
import kotlin.math.hypot

/**
 * A logical gesture made of raw touches (contract §4). Coordinates are in dp
 * of the window. Android thresholds (configured for mobile, not copied from
 * the web): tap = down→up < 500 ms within 10 dp; long press ≥ 500 ms within
 * 10 dp; double tap = a second tap starting ≤ 300 ms after the first ended,
 * ≤ 20 dp away (emitted in addition to that second tap); a drag beyond the
 * tap slop is a [Drag], which the glue turns into a scroll (when a scrollable
 * container is under it) or a swipe. Multi-touch (pinch, zoom) produces nothing.
 */
internal sealed class Gesture {
    abstract val x: Float
    abstract val y: Float
    abstract val downT: Long

    data class Tap(override val x: Float, override val y: Float, override val downT: Long, val upT: Long) : Gesture()
    data class DoubleTap(override val x: Float, override val y: Float, override val downT: Long) : Gesture()
    data class LongPress(override val x: Float, override val y: Float, override val downT: Long, val durationMs: Long) : Gesture()
    data class Drag(
        override val x: Float,
        override val y: Float,
        override val downT: Long,
        val dx: Float,
        val dy: Float,
        val durationMs: Long,
    ) : Gesture() {
        val vertical: Boolean get() = abs(dy) >= abs(dx)
        val direction: String get() = if (abs(dx) >= abs(dy)) (if (dx < 0) "left" else "right") else if (dy < 0) "up" else "down"
    }
}

internal class GestureClassifier {
    private class Down(val x: Float, val y: Float, val t: Long, var maxDist: Float, var lastX: Float, var lastY: Float)

    private val downs = HashMap<Int, Down>()
    private var multi = false
    private var lastTap: Triple<Float, Float, Long>? = null
    private var lastTapPaired = false

    fun down(id: Int, x: Float, y: Float, t: Long) {
        if (downs.isNotEmpty()) {
            // A second concurrent pointer: pinch/zoom, never a tap or swipe.
            multi = true
            for (d in downs.values) d.maxDist = Float.POSITIVE_INFINITY
        }
        downs[id] = Down(x, y, t, if (multi) Float.POSITIVE_INFINITY else 0f, x, y)
    }

    fun move(id: Int, x: Float, y: Float) {
        val d = downs[id] ?: return
        d.lastX = x
        d.lastY = y
        val dist = hypot(x - d.x, y - d.y)
        if (dist > d.maxDist) d.maxDist = dist
    }

    fun cancel() {
        downs.clear()
        multi = false
    }

    /** The gestures this pointer-up completes (0, 1 or 2: a tap and a double tap). */
    fun up(id: Int, x: Float, y: Float, t: Long): List<Gesture> {
        val d = downs.remove(id) ?: return emptyList()
        move(id, x, y)
        val dist = maxOf(d.maxDist, hypot(x - d.x, y - d.y))
        val wasMulti = multi
        if (downs.isEmpty()) multi = false
        if (wasMulti || !dist.isFinite()) return emptyList()
        val held = t - d.t
        if (dist <= TAP_SLOP_DP) {
            if (held >= LONG_PRESS_MS) {
                lastTap = null
                return listOf(Gesture.LongPress(d.x, d.y, d.t, held))
            }
            val out = ArrayList<Gesture>(2)
            out.add(Gesture.Tap(d.x, d.y, d.t, t))
            val prev = lastTap
            if (prev != null && !lastTapPaired && d.t - prev.third <= DOUBLE_MAX_MS && hypot(d.x - prev.first, d.y - prev.second) <= DOUBLE_SLOP_DP) {
                out.add(Gesture.DoubleTap(d.x, d.y, d.t))
                lastTapPaired = true
            } else {
                lastTapPaired = false
            }
            lastTap = Triple(d.x, d.y, t)
            return out
        }
        lastTap = null
        val dx = x - d.x
        val dy = y - d.y
        if (hypot(dx, dy) < DRAG_MIN_DP) return emptyList()
        return listOf(Gesture.Drag(d.x, d.y, d.t, dx, dy, held))
    }

    companion object {
        const val TAP_SLOP_DP = 10f
        const val LONG_PRESS_MS = 500L
        const val DOUBLE_MAX_MS = 300L
        const val DOUBLE_SLOP_DP = 20f
        const val DRAG_MIN_DP = 24f

        /** A drag faster than this (and not over a scrollable container) is a swipe. */
        const val SWIPE_MAX_MS = 1000L
    }
}
