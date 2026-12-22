package de.ytab.app

import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Draw at the viewport edge, never over fixed tabs, dialog actions or the final row. */
private fun Modifier.bottomFade(state: ScrollableState, surface: Color) = drawWithCache {
    if (!state.canScrollForward || size.isEmpty())
        return@drawWithCache onDrawWithContent { drawContent() }
    val depth = minOf(size.height, 22.dp.toPx())
    val top = size.height - depth
    val fade =
        Brush.verticalGradient(
            0f to surface.copy(alpha = 0f),
            .85f to surface,
            1f to surface,
            startY = top,
            endY = size.height,
        )
    onDrawWithContent {
        drawContent()
        drawRect(fade, topLeft = Offset(0f, top), size = Size(size.width, depth))
    }
}

@Composable
internal fun FadingGrid(
    columns: GridCells,
    modifier: Modifier = Modifier,
    state: LazyGridState = rememberLazyGridState(),
    content: LazyGridScope.() -> Unit,
) {
    LazyVerticalGrid(
        columns,
        modifier.bottomFade(state, MaterialTheme.colorScheme.surface),
        state = state,
        content = content,
    )
}

@Composable
internal fun FadingColumn(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    surface: Color = MaterialTheme.colorScheme.surface,
    content: LazyListScope.() -> Unit,
) {
    LazyColumn(modifier.bottomFade(state, surface), state = state, content = content)
}

@Composable
internal fun Modifier.scrollWithFade(surface: Color = MaterialTheme.colorScheme.surface): Modifier {
    val state = rememberScrollState()
    return bottomFade(state, surface).verticalScroll(state)
}
