package de.ytab.app

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

internal fun <T> navigationTween() = tween<T>(durationMillis = 280, easing = FastOutSlowInEasing)

// These short, full-width tab strips should not pre-jump to the page next to a distant target.
internal suspend fun PagerState.animateToTab(index: Int) {
    if (layoutInfo.pageSize == 0) {
        scrollToPage(index)
        return
    }
    if (kotlin.math.abs(index - currentPage) < 3) {
        animateScrollToPage(index, animationSpec = navigationTween())
        return
    }
    scroll {
        updateTargetPage(index)
        val distance =
            getOffsetDistanceInPages(index) * (layoutInfo.pageSize + layoutInfo.pageSpacing)
        var consumed = 0f
        animate(0f, distance, animationSpec = navigationTween()) { offset, _ ->
            consumed += scrollBy(offset - consumed)
        }
    }
}

/** Each indicator uses the pager's drawing position, including an incomplete or cancelled swipe. */
@Composable
internal fun <T> IconTabs(
    pager: PagerState,
    items: List<T>,
    label: (T) -> Int,
    image: @Composable (T) -> ImageVector,
    bottom: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val color = if (bottom) MaterialTheme.colorScheme.primary else Color.White
    Row(
        Modifier.fillMaxWidth().height(48.dp).drawBehind {
            val width = size.width / items.size
            val h = 3.dp.toPx()
            val x = width * (pager.currentPage + pager.currentPageOffsetFraction)
            if (bottom) {
                val marker = minOf(36.dp.toPx(), width * .5f)
                drawRoundRect(
                    color,
                    Offset(x + (width - marker) / 2, 2.dp.toPx()),
                    Size(marker, h),
                    CornerRadius(h / 2),
                )
            } else drawRect(color, Offset(x, size.height - h), Size(width, h))
        }
    ) {
        items.forEachIndexed { index, item ->
            val active = pager.currentPage == index
            Box(
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .semantics { selected = active }
                    .clickable(role = Role.Tab) {
                        scope.launch { pager.animateToTab(index) }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    image(item),
                    stringResource(label(item)),
                    tint =
                        if (active) color
                        else LocalContentColor.current.copy(alpha = if (bottom) .62f else .78f),
                )
            }
        }
    }
}
