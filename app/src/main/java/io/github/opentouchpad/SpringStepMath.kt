package io.github.opentouchpad

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Exact transition of an underdamped spring with a fixed target over one frame.
 * For displacement d = x - target, d'' + 2 ζω d' + ω² d = 0.
 * Each animation owns its coefficients. Reuse them across axes and equal frame intervals.
 */
internal class SpringStepMath {
    private var lastDt = 0f
    private var lastOmega = 0f
    private var lastZeta = 0f
    private var xx = 1.0
    private var xv = 0.0
    private var vx = 0.0
    private var vv = 1.0

    fun prepare(dtSec: Float, omega: Float, zeta: Float) {
        if (dtSec == lastDt && omega == lastOmega && zeta == lastZeta) return
        lastDt = dtSec
        lastOmega = omega
        lastZeta = zeta
        val w = omega.toDouble()
        val damping = w * zeta
        val wd = sqrt(w * w - damping * damping)
        val decay = exp(-damping * dtSec)
        val c = decay * cos(wd * dtSec)
        val s = decay * sin(wd * dtSec) / wd
        xx = c + damping * s
        xv = s
        vx = -w * w * s
        vv = c - damping * s
    }

    inline fun advance(
        value: Float,
        velocity: Float,
        target: Float,
        min: Float = Float.NEGATIVE_INFINITY,
        max: Float = Float.POSITIVE_INFINITY,
        write: (Float, Float) -> Unit,
    ) {
        val displacement = value.toDouble() - target
        val next = (target + xx * displacement + xv * velocity).toFloat()
        val speed = (vx * displacement + vv * velocity).toFloat()
        // Remove only momentum pushing against a hard stop. Allow immediate return.
        when {
            next <= min -> write(min, speed.coerceAtLeast(0f))
            next >= max -> write(max, speed.coerceAtMost(0f))
            else -> write(next, speed)
        }
    }
}
