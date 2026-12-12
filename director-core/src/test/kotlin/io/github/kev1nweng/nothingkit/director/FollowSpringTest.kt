package io.github.kev1nweng.nothingkit.director

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.max

class FollowSpringTest {
    private val ms = 1_000_000L

    @Test
    fun firstRetargetStartsAtTheTargetAtRest() {
        val s = FollowSpring()
        assertEquals(500.0, s.retarget(500.0, 0), 1e-9)
        assertEquals(0.0, s.velocity, 1e-9)
        assertTrue(s.settled())
    }

    @Test
    fun retargetKeepsPositionAndVelocity() {
        val s = FollowSpring()
        s.retarget(0.0, 0)
        s.retarget(300.0, 10 * ms)
        val x = s.evaluate(60 * ms)
        val v = s.velocity
        assertEquals(x, s.retarget(600.0, 60 * ms), 1e-6)
        assertEquals(v, s.velocity, 1e-6)
    }

    @Test
    fun aRampTrailsByTwoZetaOverOmega() {
        // 2 px/ms, retargeted every 8 ms like touch events.
        val s = FollowSpring()
        val v = 2000.0
        var t = 0L
        while (t <= 800 * ms) {
            s.retarget(v * (t / 1e9), t)
            t += 8 * ms
        }
        val lagMs = (v * 0.8 - s.evaluate(800 * ms)) / (v / 1000.0)
        // The 2ζ/ω trail plus half the retarget interval (zero-order-held targets).
        val expectMs = 2 * FollowSpring.DAMPING / (2 * PI / FollowSpring.RESPONSE) * 1000.0 + 4.0
        assertEquals(expectMs, lagMs, 1.5)
    }

    @Test
    fun aStoppingRampSwingsPastLikeIos() {
        // iOS 27 (docs/gesture-start.md §10.1): 1100 pt/s stopped dead, the card went ≈9 pt
        // past and swung back. Here 1100 px/s over 200 ms, then held.
        val s = FollowSpring()
        var t = 0L
        while (t <= 200 * ms) {
            s.retarget(1100.0 * (t / 1e9), t)
            t += 8 * ms
        }
        val end = 1100.0 * 0.2
        var peak = 0.0
        for (k in 0 until 600) peak = max(peak, s.evaluate(200 * ms + k * ms))
        assertTrue("overshoot ${peak - end}", peak - end in 5.0..20.0)
        assertEquals(end, s.evaluate(200 * ms + 1000 * ms), 0.5)
        assertTrue(s.settled(0.5))
    }

    @Test
    fun theClockNeverRunsBackward() {
        val s = FollowSpring()
        s.retarget(0.0, 0)
        s.retarget(300.0, 10 * ms)
        val later = s.evaluate(50 * ms)
        assertEquals(later, s.evaluate(40 * ms), 1e-9)
        // A retarget stamped before the last evaluation starts from the evaluated state.
        assertEquals(later, s.retarget(400.0, 45 * ms), 1e-9)
    }

    @Test
    fun beginResetsSoAGestureStartsFromItsFirstTarget() {
        val s = FollowSpring()
        s.retarget(0.0, 0)
        s.retarget(500.0, 10 * ms)
        s.evaluate(200 * ms)
        s.begin()
        assertEquals(50.0, s.retarget(50.0, 300 * ms), 1e-9)
        assertEquals(0.0, s.velocity, 1e-9)
    }
}
