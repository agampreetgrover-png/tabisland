package com.tabisland

import android.view.HapticFeedbackConstants
import kotlin.math.abs
import kotlin.math.sqrt

/** How a [Spring] feels: [response] ≈ seconds per oscillation, [damping] 1 = never overshoots, below 1 = bounces. */
class Spec(val response: Float, val damping: Float)

/** Every spring the island moves on, and the pure rules of the gestures and haptics around them. */
object Motion {
    // growing overshoots once, by 1.5-3 %: alive, not wobbly. "Melt": the pill widens first and then drops
    val EXPAND_W = Spec(0.36f, 0.8f)
    val EXPAND_H = Spec(0.46f, 0.76f)
    // shrinking (and the snap back of a swipe up) is quick and never overshoots, or the pill would dip below the
    // camera hole; it pulls up first and then narrows
    val COLLAPSE_W = Spec(0.34f, 1f)
    val COLLAPSE_H = Spec(0.26f, 1f)
    // the second bubble leaving the pill, and sinking back into it
    val SPLIT = Spec(0.38f, 0.78f)
    val MERGE = Spec(0.26f, 1f)
    // content must have cleared before the pill closes over it: twice as fast out as in. It is gone after ~120 ms,
    // inside the 150 ms after which the service lists the new card for TalkBack
    val CONTENT = Spec(0.26f, 1f)
    val CONTENT_OUT = Spec(0.12f, 1f)
    val PRESS = Spec(0.2f, 0.9f)
    val DIM = Spec(1.2f, 1f)
    /** A pulled pill let go. */
    val PULL = Spec(0.32f, 0.7f)

    /** The most a pull stretches the island: 5 % of its height. */
    const val STRETCH = 0.05f

    /** Rubber band: how much of the give, −1..1 and never quite reached, a pull of [x] uses; half of it at [half]. */
    fun band(x: Float, half: Float): Float = x / (abs(x) + half)

    /**
     * Stretch (−1..1 of [STRETCH]) at [p] of a drag between pill and card. The skin tightens on the way, then resists
     * past either end, where the size itself stops.
     */
    fun dragStretch(p: Float): Float {
        val within = p.coerceIn(0f, 1f)
        return 0.4f * within + 0.6f * band(p - within, 0.12f)
    }

    /** Scale across a stretch of [along]: about constant volume (the depth shares it), so it narrows by half as much. */
    fun across(along: Float): Float = 1f / sqrt(along)

    /** Whether a drag at [p] commits when released. Once past halfway it takes a little more to come back, so a
     * trembling finger can't tick over and over. */
    fun pastHalf(p: Float, was: Boolean): Boolean = p > if (was) 0.45f else 0.5f

    /** The haptic for one visible change: opening a card, closing one, or a pill growing for something new. */
    fun haptic(wasCard: Boolean, card: Boolean, grew: Boolean): Int? = when {
        card && !wasCard -> HapticFeedbackConstants.CONFIRM
        wasCard && !card -> HapticFeedbackConstants.CLOCK_TICK
        grew -> HapticFeedbackConstants.CONTEXT_CLICK
        else -> null
    }
}
