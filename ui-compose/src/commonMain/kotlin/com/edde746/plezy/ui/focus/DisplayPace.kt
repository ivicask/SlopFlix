package com.edde746.plezy.ui.focus

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The display's pace for the UI. While a film plays with frame rate matching, the display runs at the film's rate
 * (24, 25 or 30 Hz): a frame lasts 33–42 ms, so a 120–200 ms animation is a few jerky steps that hold back where a
 * press lands. Then [slow], and focus and the player's panels move at once instead of animating.
 */
object DisplayPace {
    /** The display shows under 40 frames a second. Set by the platform (Android: the player's display mode). */
    var slow by mutableStateOf(false)

    /** [tween] of [ms], or a snap while [slow]. */
    fun <T> spec(ms: Int): AnimationSpec<T> = if (slow) snap() else tween(ms)

    /** A fade in of [ms], none while [slow]. */
    fun fadeIn(ms: Int): EnterTransition = if (slow) EnterTransition.None else fadeIn(tween(ms))

    /** A fade out of [ms], none while [slow]. */
    fun fadeOut(ms: Int): ExitTransition = if (slow) ExitTransition.None else fadeOut(tween(ms))
}
