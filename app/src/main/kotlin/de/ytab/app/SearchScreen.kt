package de.ytab.app

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import de.ytab.core.Clip
import de.ytab.youtube.SearchDuration
import kotlinx.coroutines.*

@Composable
internal fun SearchScreen(vm: MainModel, screen: Screen) {
    val term = vm.query.text.toString().trim()
    val route = screen.route
    val options by vm.options.collectAsStateWithLifecycle()
    val confirmed = term.isNotEmpty() && term == route.key
    val active = screen === vm.screen && !vm.expanded
    val auto = screen.canPreview(term, options.searchAsYouType)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(screen, lifecycle, term, active, confirmed, auto) {
        if (!active) return@LaunchedEffect
        screen.editDraft(term)
        if (!confirmed) vm.cancelSearchPreview(screen)
        if (!auto) {
            screen.suggestedFor = ""
            screen.onlineSuggestions = emptyList()
            return@LaunchedEffect
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                delay(240)
                if (screen.suggestedFor != term) launch {
                    val matches = vm.graph.youtube.suggestions(term)
                    ensureActive()
                    screen.suggestedFor = term
                    screen.onlineSuggestions = matches
                }
                delay(360)
                if (screen.searchTerm != term) vm.previewSearch(screen, term)
                awaitCancellation()
            } finally {
                vm.cancelSearchPreview(screen)
            }
        }
    }
    val recent =
        if (options.searchHistory && !confirmed)
            vm.queries.collectAsStateWithLifecycle(emptyList()).value
        else emptyList()
    val choices =
        if (confirmed) emptyList()
        else {
            // Only keep completions that still match when the input changes.
            val matches = when {
                !auto -> emptyList()
                screen.suggestedFor == term -> screen.onlineSuggestions
                else -> screen.onlineSuggestions.filter { it.startsWith(term, true) }
            }
            suggestions(term, recent, matches)
        }
    val results = screen.remote.takeIf { (confirmed || auto) && screen.searchTerm == term }
    val keyboard = LocalSoftwareKeyboardController.current
    val videos = remember(results?.videos, results?.stats, route.order) {
        results?.orderedVideos(route.order).orEmpty()
    }
    val grid = remember(screen) { LazyGridState(screen.searchIndex, screen.searchOffset) }
    var initialized by remember(grid) { mutableStateOf(false) }
    LaunchedEffect(term, route.order, route.duration, confirmed) {
        if (initialized) grid.requestScrollToItem(0)
        initialized = true
    }
    DisposableEffect(grid) {
        onDispose {
            screen.searchIndex = grid.firstVisibleItemIndex
            screen.searchOffset = grid.firstVisibleItemScrollOffset
        }
    }
    Column(Modifier.fillMaxSize()) {
        if (confirmed || auto) SearchFilters(vm, screen)
        PullToRefreshBox(
            isRefreshing = results?.refreshing == true,
            onRefresh = { if (active && results != null) vm.refresh() },
            modifier = Modifier.fillMaxWidth().weight(1f),
        ) {
            FadingGrid(GridCells.Adaptive(365.dp), Modifier.fillMaxSize(), state = grid) {
                items(choices, span = { GridItemSpan(maxLineSpan) }, key = { "query:${it.term}" }) {
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            keyboard?.hide()
                            vm.search(it.term)
                        }.padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (it.recent) Icons.Default.History else Icons.Default.Search,
                            null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            it.term,
                            Modifier.weight(1f).padding(horizontal = 16.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Action(
                            Icons.Default.NorthWest,
                            R.string.fill_search,
                        ) {
                            vm.query.setTextAndPlaceCursorAtEnd(it.term)
                            screen.searchFocus.requestFocus()
                            keyboard?.show()
                        }
                    }
                }
                if (results == null) return@FadingGrid
                items(results.matches, key = { it.id }) { channel ->
                    ChannelRow(channel.name, channel.avatar, channel.subtitle, channel.description) {
                        keyboard?.hide()
                        vm.navigate(Route(Page.CHANNEL, channel.id, channel.name))
                    }
                }
                items(videos, key = { it.id }) { video ->
                    VideoRow(vm, Clip(video), results.stats[video.id]) {
                        keyboard?.hide()
                        vm.play(video)
                    }
                }
                if (videos.isEmpty() && results.matches.isEmpty() && !results.refreshing)
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        SearchStatus(results) { vm.refresh() }
                    }
                moreResults(vm, results)
            }
        }
    }
}

@Composable
private fun SearchStatus(results: Results, retry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (results.loading) {
            var show by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(300)
                show = true
            }
            if (show) CircularProgressIndicator()
        } else {
            val label = when {
                results.limited -> R.string.rate_limit
                results.failed -> R.string.error
                else -> R.string.empty_search
            }
            Text(stringResource(label))
            if (results.failed) TextButton(retry) { Text(stringResource(R.string.retry)) }
        }
    }
}

private val SearchDuration.label
    get() = when (this) {
        SearchDuration.ANY -> R.string.any_duration
        SearchDuration.SHORT -> R.string.duration_short
        SearchDuration.MEDIUM -> R.string.duration_medium
        SearchDuration.LONG -> R.string.duration_long
    }

@Composable
private fun SearchFilters(vm: MainModel, screen: Screen) {
    val route = screen.route
    var dialog by remember { mutableIntStateOf(0) }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(
            selected = route.order != SearchOrder.RELEVANCE,
            onClick = { dialog = R.string.sort_loaded },
            label = { Text(stringResource(route.order.label)) },
            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(18.dp)) },
        )
        FilterChip(
            selected = route.duration != SearchDuration.ANY,
            onClick = { dialog = R.string.duration },
            label = { Text(stringResource(route.duration.label)) },
            leadingIcon = { Icon(Icons.Default.Schedule, null, Modifier.size(18.dp)) },
        )
    }
    if (dialog != 0) ChoiceDialog(dialog, { dialog = 0 }) {
        if (dialog == R.string.sort_loaded)
            SearchOrder.entries.forEach { order ->
                Choice(stringResource(order.label), order == route.order) {
                    screen.route = route.copy(order = order)
                    dialog = 0
                }
            }
        else SearchDuration.entries.forEach { duration ->
            Choice(stringResource(duration.label), duration == route.duration) {
                vm.changeSearchDuration(duration)
                dialog = 0
            }
        }
    }
}
