package de.ytab.app

import android.view.RoundedCorner
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.math.sqrt

internal val MiniPlayerHeight = 68.dp

internal const val ShortAspect = 9f / 16f

internal fun portraitHeight(width: Dp, height: Dp, landscape: Boolean, tablet: Boolean): Dp {
    val limit =
        when {
            tablet -> height - 190.dp
            landscape -> height
            else -> height * .66f
        }
    return minOf(width / ShortAspect, limit.coerceAtLeast(0.dp))
}

internal data class MiniPlayerInsets(val start: Dp = 0.dp, val end: Dp = 0.dp) {
    // The safe arc alone would leave the thumbnail tangent to the physical glass.
    val thumbnailStart
        get() = maxOf(12.dp, start + 6.dp)

    val controlsEnd
        get() = maxOf(6.dp, end + 4.dp)
}

/** Only the part of each bottom corner still inside the edge-to-edge pane's safe drawing area. */
@Composable
internal fun rememberMiniPlayerInsets(): MiniPlayerInsets {
    val view = LocalView.current
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val safe = WindowInsets.safeDrawing
    // Android reports the corner center in window coordinates, also in split screen.
    val window = LocalWindowInfo.current.containerSize
    val left = safe.getLeft(density, direction)
    val right = window.width - safe.getRight(density, direction)
    val bottom = window.height - safe.getBottom(density)
    return remember(view, density, direction, left, right, bottom) {
        val insets = view.rootWindowInsets ?: return@remember MiniPlayerInsets()
        fun inset(position: Int): Dp {
            val corner = insets.getRoundedCorner(position) ?: return 0.dp
            val center = corner.center
            val dx =
                if (position == RoundedCorner.POSITION_BOTTOM_LEFT) center.x - left
                else right - center.x
            return with(density) { cornerInsetPx(corner.radius, dx, bottom - center.y).toDp() }
        }
        val leftInset = inset(RoundedCorner.POSITION_BOTTOM_LEFT)
        val rightInset = inset(RoundedCorner.POSITION_BOTTOM_RIGHT)
        if (direction == LayoutDirection.Ltr) MiniPlayerInsets(leftInset, rightInset)
        else MiniPlayerInsets(rightInset, leftInset)
    }
}

// At the bar's bottom edge, the horizontal distance to the arc is sqrt(r² - dy²).
// Round the distance down so even a fractional pixel of overlap moves the image inward.
internal fun cornerInsetPx(radius: Int, dx: Int, dy: Int): Int {
    if (radius <= 0 || dx <= 0 || dy <= 0) return 0
    val squared = radius.toDouble() * radius - dy.toDouble() * dy
    return (dx - sqrt(squared.coerceAtLeast(0.0)).toInt()).coerceAtLeast(0)
}

/** Smoothstep over a segment of the same reversible drag, with zero velocity at both ends. */
private fun playerEase(progress: Float, start: Float, end: Float): Float {
    val x = ((progress - start) / (end - start)).coerceIn(0f, 1f)
    return x * x * (3f - 2f * x)
}

/** Read progress during layout/draw. Compose only swaps controls at the two boundaries. */
@Stable
internal class PlayerMotion(initial: Float) {
    var progress by mutableFloatStateOf(initial)
    var dragging by mutableStateOf(false)

    fun expandedOnRelease(mini: Boolean, travelDp: Float, velocityDp: Float): Boolean {
        val moved = (if (mini) 1f - progress else progress) * travelDp
        val threshold = minOf(.32f * travelDp, 148f)
        // A fast tap just beyond touch slop must not fling the whole player.
        if (moved >= minOf(12f, threshold) && kotlin.math.abs(velocityDp) > 650f)
            return velocityDp < 0f
        return if (moved >= threshold) mini else !mini
    }

    val showControls by derivedStateOf(structuralEqualityPolicy()) { progress < .08f }
    val compact by derivedStateOf(structuralEqualityPolicy()) { progress >= .78f }
    val controlsAlpha
        get() = 1f - playerEase(progress, 0f, .08f)

    val headerShade
        get() = 1f - playerEase(progress, 0f, .26f)

    // Keep an opaque background until the details have completely faded.
    val detailsAlpha
        get() = 1f - playerEase(progress, .22f, .58f)

    val sheetAlpha
        get() = 1f - playerEase(progress, .58f, .78f)

    val barAlpha
        get() = playerEase(progress, .78f, .98f)
}
