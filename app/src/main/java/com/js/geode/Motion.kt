package com.js.geode

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import kotlin.math.roundToInt

/**
 * Motion system (v0.1.1). JS: "nothing should be instant, use Apple-like
 * fluid animations but optimized." Rules followed here:
 * - Transform + alpha only (scale / slide / fade). No blur, no heavy work.
 * - Spring physics for press + pop, easeOutCubic tweens for entrances.
 * - 250–400ms, staggered 60–80ms, offsets small (8–12dp).
 * - Press feedback never changes layout bounds: graphicsLayer scale
 *   only, around the composable's own centre.
 */

/** Apple-like spring: slightly under-damped so it settles with a soft overshoot. */
fun fluidSpring() = spring<Float>(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)

fun pressSpring() = spring<Float>(dampingRatio = 0.8f, stiffness = 600f)

/** Entrance tween: fast ease-out, 300ms. */
fun enterTween(delayMillis: Int = 0) = tween<Float>(durationMillis = 300, delayMillis = delayMillis)

/**
 * The FLIP card -> Detail animation (v0.1.39) — the demo rev10 FLIP,
 * ported exactly as JS locked it in (FLIP, 400ms, 1x, Dark):
 * "FLIP — surface on spring 0.8/380, linear progress for body +
 * scrub, 400ms body timing, one title gliding, surface grows with
 * border, body fades in 2nd half". The Jetsnack shared-element
 * approach (v0.1.38: SharedTransitionLayout + sharedBounds on the
 * spatial spring) is DELETED — JS rejected it on his phone ("weird
 * fade, the card stays inside the details page", "too fast, no
 * fluidity", "the box doesn't expand only the title goes up"), and
 * the demo's FLIP won his pick after ten revisions.
 *
 * How it moves (see FlipDetail.kt):
 * - TWO Animatables, both driven in parallel for the same flight:
 *   a LINEAR progress (body alpha, title swap) and an EASED surface
 *   position (surface rect, moving title, moving chips, corners).
 * - OPEN: the surface runs an emphasized TWEEN (400ms) — the same
 *   profile both directions would give, and the open JS called
 *   smooth. CLOSE: the surface runs the spatial spring below
 *   (dampingRatio 0.8, stiffness 380), slightly underdamped, so the
 *   card overshoots a touch past its resting size and settles back
 *   with the small bounce JS liked "when it comes back down". The
 *   spring has NO fixed duration — it settles in ~380ms for Geode's
 *   card -> Detail distances; 380 is the spring STIFFNESS, not a
 *   duration, and must never be read as one.
 * - The body (takeaways, Summary, meta line, buttons) and the top
 *   bar fade on min(progress, e) — keyed to the SURFACE on a spring
 *   close, so the body is gone ~100ms in, long before the title
 *   lands (rev10 fix: the body used to fade on the linear progress
 *   alone while the surface rode the fast spring, so the title
 *   landed on the still-visible body and they collided — the scrub
 *   was clean and the real close was not).
 * - The date is NOT a moving element and NOT a stationary element in
 *   the surface: it lives only on the card, snapped to 0 the moment
 *   a tap starts the open (instant removal) and fading back in over
 *   ~120ms only AFTER the close has fully completed (never a pop).
 *
 * [FLIP_DURATION_MS] is the ONE duration: 400ms, fixed. Geode ships
 * one animation (FLIP at 400ms) — no duration slider, no slow-mo, no
 * variant picker (those live only in the demo).
 */

/** Material 3 emphasized easing — cubic-bezier(0.2, 0, 0, 1). The
 * HTML prototype's curve, and the FLIP open's tween. */
val emphasizedEasing = CubicBezierEasing(0.2f, 0.0f, 0.0f, 1.0f)

/** The FLIP flight duration, milliseconds. Fixed at 400 — the value
 * JS locked in. The 380 spring stiffness is NOT this number. */
const val FLIP_DURATION_MS = 400

/** Linear interpolation — the only math the FLIP needs. */
fun flipLerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

/** Dp interpolation (corner radius: 14dp card radius -> 0dp). */
fun flipLerp(a: Dp, b: Dp, t: Float): Dp = a + (b - a) * t

/** The FLIP close spring (v0.1.38's spatial spring, kept): damping
 * 0.8, stiffness 380 — slightly underdamped, so the card settles
 * with the small bounce on landing. Also the spring the demo's
 * scrub mirror used. The open does NOT use it (emphasized tween). */
fun <T> spatialExpressiveSpring() = spring<T>(dampingRatio = 0.8f, stiffness = 380f)

/**
 * Press feedback for every tappable element: scale to 0.97 while pressed,
 * spring back on release, within ~100ms of touch-down. Uses pointer
 * events only (never consumes them), so the underlying click / ripple
 * still fires. When [enabled] is false the scale stays at 1 — a disabled
 * button must still look disabled (its colours say so), not animate.
 */
fun Modifier.pressScale(enabled: Boolean = true): Modifier = composed {
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = pressSpring(),
        label = "pressScale"
    )
    this
        .graphicsLayer { scaleX = scale; scaleY = scale }
        .pointerInput(enabled) {
            // awaitEachGesture / awaitFirstDown never consume the event,
            // so the underlying click + ripple still fire. (Compose 1.10
            // moved awaitPointerEventScope out of ui.input.pointer, so
            // the gesture helpers are used instead.)
            awaitEachGesture {
                awaitFirstDown()
                pressed = true
                waitForUpOrCancellation()
                pressed = false
            }
        }
}

/** 12dp slide offset in px, from the current density. Compose 1.10's
 *  slideInVertically lambda is (fullHeight: Int) -> Int with no Density
 *  receiver, so the px value has to be computed outside the lambda. */
@Composable
fun enterSlideOffsetPx(): Int = (LocalDensity.current.density * 12).roundToInt()

/**
 * Staggered fade + small slide-in for lists / rows / onboarding bullets.
 * [index] staggers by 70ms (capped by the caller where lists are long).
 * [visible] is driven true once, shortly after first composition.
 */
@Composable
fun StaggeredIn(
    index: Int,
    visible: Boolean,
    content: @Composable ColumnScope.() -> Unit
) {
    val delay = (index.coerceIn(0, 8)) * 70
    val offsetPx = enterSlideOffsetPx()
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(300, delayMillis = delay)) +
            slideInVertically(tween(300, delayMillis = delay)) { offsetPx },
        exit = fadeOut(tween(200))
    ) {
        androidx.compose.foundation.layout.Column(content = content)
    }
}

/** Shared text-field colours: text, label and placeholder all come from
 *  theme tokens, never the black default. Used by every text field. */
@Composable
fun geodeTextFieldColors(): TextFieldColors {
    val scheme = MaterialTheme.colorScheme
    val n = LocalNeutral.current
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = scheme.onBackground,
        unfocusedTextColor = scheme.onBackground,
        disabledTextColor = n.secondaryText,
        focusedLabelColor = n.secondaryText,
        unfocusedLabelColor = n.secondaryText,
        focusedPlaceholderColor = n.secondaryText,
        unfocusedPlaceholderColor = n.secondaryText,
        cursorColor = scheme.onBackground,
        focusedBorderColor = scheme.onBackground,
        unfocusedBorderColor = n.border
    )
}
