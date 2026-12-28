package com.tabisland

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sign

/**
 * Spring in Apple's terms: [response] ≈ seconds per oscillation, damping ratio (1 = no overshoot, <1 = bounce).
 * Retargeting keeps the current value and velocity, so interrupted motion never jumps.
 */
class Spring(var value: Float) {
    var velocity = 0f
    var target = value

    fun step(dt: Float, response: Float, damping: Float) {
        val w = 2f * PI.toFloat() / response
        velocity += (-w * w * (value - target) - 2f * damping * w * velocity) * dt
        value += velocity * dt
    }

    /** One frame, in steps short enough to stay stable. */
    fun advance(dt: Float, spec: Spec) {
        var left = dt
        while (left > 0f) { val d = min(left, 0.004f); step(d, spec.response, spec.damping); left -= d }
    }

    /** Caps speed towards the target at what a critically damped [spec] can absorb without passing it. */
    fun calm(spec: Spec) {
        val way = target - value
        val cap = abs(way) * 0.9f * 2f * PI.toFloat() / spec.response
        if (velocity * way >= 0f && abs(velocity) > cap) velocity = cap * sign(way)
    }

    fun settled(eps: Float) = abs(value - target) < eps && abs(velocity) < eps * 20

    fun snap() { value = target; velocity = 0f }
}
