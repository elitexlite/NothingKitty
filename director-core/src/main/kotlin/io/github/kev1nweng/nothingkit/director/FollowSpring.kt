package io.github.kev1nweng.nothingkit.director

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The drag's follow spring (docs/gesture-start.md §10): while the finger is down the dragged
 * displacement is a spring chasing the finger, retargeted at every touch event with position and
 * velocity kept: iOS's tracking mode (`SBHomeGestureSwitcherModifier`, ζ 0.577 / 0.145 s,
 * confirmed on the iOS 27 simulator: the card overshoots a stopping finger by ≈10 % of its last
 * move and swings back). Closed form, evaluated at any time; a held finger sends no events, so
 * the frame driver evaluates it. The clock never runs backward: an evaluation before the last
 * one is taken at the last one's time. Times are CLOCK_MONOTONIC ns, values px, velocities px/s.
 */
class FollowSpring(
    private val response: Double = RESPONSE,
    private val damping: Double = DAMPING,
) {
    var target = 0.0
        private set

    /** The value at the last evaluation. */
    var value = 0.0
        private set

    /** The velocity then, px/s. */
    var velocity = 0.0
        private set

    var initialized = false
        private set

    private var x0 = 0.0
    private var v0 = 0.0
    private var t0 = 0L
    private var last = 0L

    /** A new gesture: the next retarget starts at its target, at rest. */
    fun begin() {
        initialized = false
    }

    /** Heads for [newTarget] from its state at [nowNanos], keeping position and velocity; returns the value. */
    fun retarget(newTarget: Double, nowNanos: Long): Double {
        if (!initialized) {
            initialized = true
            last = nowNanos
            start(newTarget, 0.0, newTarget, nowNanos)
            return value
        }
        val now = evaluateAt(nowNanos)
        start(value, velocity, newTarget, now)
        return value
    }

    /** The value at [nowNanos]; also refreshes [velocity]. */
    fun evaluate(nowNanos: Long): Double {
        if (initialized) evaluateAt(nowNanos)
        return value
    }

    /** Whether it is within [epsilonPx] of rest at its target. */
    fun settled(epsilonPx: Double = 0.5): Boolean {
        if (!initialized) return true
        val x = value - target
        val v = velocity / (2.0 * PI / response)
        return x * x + v * v < epsilonPx * epsilonPx
    }

    private fun evaluateAt(nowNanos: Long): Long {
        val now = maxOf(nowNanos, last)
        last = now
        val t = (now - t0) / 1e9
        val w = 2.0 * PI / response
        val z = damping
        val x: Double
        val v: Double
        if (abs(z - 1.0) < 1e-4) {
            val c = v0 + w * x0
            val e = exp(-w * t)
            x = e * (x0 + c * t)
            v = e * (v0 - w * c * t)
        } else if (z < 1.0) {
            val a = z * w
            val wd = w * sqrt(1.0 - z * z)
            val b = (v0 + a * x0) / wd
            val e = exp(-a * t)
            val cs = cos(wd * t)
            val sn = sin(wd * t)
            x = e * (x0 * cs + b * sn)
            v = e * ((b * wd - a * x0) * cs - (x0 * wd + a * b) * sn)
        } else {
            val a = z * w
            val s = w * sqrt(z * z - 1.0)
            val r1 = -a + s
            val r2 = -a - s
            val c2 = (v0 - r1 * x0) / (r2 - r1)
            val c1 = x0 - c2
            val e1 = exp(r1 * t)
            val e2 = exp(r2 * t)
            x = c1 * e1 + c2 * e2
            v = c1 * r1 * e1 + c2 * r2 * e2
        }
        value = target + x
        velocity = v
        return now
    }

    private fun start(value: Double, velocity: Double, target: Double, nowNanos: Long) {
        this.target = target
        x0 = value - target
        v0 = velocity
        t0 = nowNanos
        this.value = value
        this.velocity = velocity
    }

    companion object {
        /** iOS's tracking response (s). */
        const val RESPONSE = 0.145

        /** iOS's tracking damping ratio. */
        const val DAMPING = 0.577
    }
}
