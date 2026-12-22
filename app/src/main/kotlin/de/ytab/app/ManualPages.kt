package de.ytab.app

import android.app.Application
import android.app.LocaleManager
import androidx.compose.runtime.*
import de.ytab.youtube.*
import java.io.IOException
import kotlinx.coroutines.*

data class FeedCoverage(val refreshed: Set<String>, val total: Int) {
    override fun toString() = "FeedCoverage(${refreshed.size}/$total)"
}

internal val Page.manual
    get() = this == Page.LIVE || this == Page.FEED || this == Page.GROUP

/**
 * Opening a tab reads its private snapshot. Only an explicit refresh starts network requests. The
 * jobs belong to the screen model, so switching tabs neither starts nor duplicates them.
 */
internal class ManualPages(
    private val graph: AppContainer,
    private val scope: CoroutineScope,
    app: Application,
) {
    private val disk = FeedSnapshots(app.cacheDir)
    private val locales = app.getSystemService(LocaleManager::class.java)
    private val pages = mutableStateMapOf<Route, Results>()
    private val jobs = mutableMapOf<Route, Job>()
    private val progress = mutableStateMapOf<Route, Float>()

    fun progress(route: Route) = progress[route] ?: 0f

    operator fun get(route: Route) = pages[route] ?: Results()

    private fun invalidate(route: Route) {
        jobs.remove(route)?.cancel()
        progress.remove(route)
        pages.remove(route)
    }

    fun invalidateLive() = invalidate(Route(Page.LIVE))

    fun invalidateGroup(name: String?) {
        if (name != null) invalidate(Route(Page.GROUP, name, name))
    }

    fun invalidateFeeds() {
        pages.keys.filter { it.page != Page.LIVE }.forEach(::invalidate)
    }

    fun load(route: Route, manual: Boolean) {
        if (!manual && route in pages) return
        val old = get(route)
        if (old.refreshing && jobs[route]?.isActive == true) return
        jobs[route]?.cancel()
        if (route.page == Page.GROUP) {
            // Opening another folder must not cancel a refresh the user explicitly started.
            pages.keys
                .filter { it.page == Page.GROUP && it != route && !get(it).refreshing }
                .forEach(::invalidate)
        }
        val live = route.page == Page.LIVE
        if (!live) progress[route] = 0f
        pages[route] =
            old.copy(
                loading = true,
                refreshing = manual,
                failed = false,
                limited = false,
                extending = false,
            )
        jobs[route] = scope.launch {
            try {
                val options = graph.settings.currentOptions()
                val subscriptions =
                    if (live) emptyMap()
                    else graph.library.subscriptions().associate { it.id to it.name }
                val all = subscriptions.keys
                val ids =
                    if (route.page == Page.GROUP)
                        all.intersect(graph.groups.members(route.key).toSet())
                    else all
                val system = locales.systemLocales[0] ?: java.util.Locale.getDefault()
                val selection =
                    LiveSelection(
                        options.liveLanguage.ifEmpty { system.language.ifBlank { "en" } },
                        options.liveCountry.ifEmpty { system.country.ifBlank { "DE" } },
                    )
                val filter =
                    if (live) selection.language + "-" + selection.country
                    else options.feedEvents.toString()
                val cached =
                    if (old.updatedMs > 0) old
                    else withContext(Dispatchers.IO) { disk.read(live, ids, filter) }
                ensureActive()
                pages[route] =
                    cached.copy(
                        loading = manual,
                        refreshing = manual,
                        extending = false,
                        failed = false,
                        limited = false,
                    )
                if (!manual) return@launch
                if (live) {
                    val page = graph.youtube.livePage(selection)
                    if (page.videos.isEmpty()) throw IOException("No live items")
                    pages[route] =
                        Results(
                            page.videos,
                            stats = page.stats,
                            next = page.next,
                            updatedMs = System.currentTimeMillis(),
                        )
                } else {
                    var rendered: VideoPage? = null
                    graph.youtube
                        .feedUpdates(
                            ids.toList(),
                            true,
                            all,
                            VideoPage(cached.videos, stats = cached.stats),
                            options.feedEvents,
                        )
                        .collect { update ->
                            ensureActive()
                            if (update.channelNames.isNotEmpty()) {
                                val changed =
                                    update.channelNames.filter { (id, name) ->
                                        subscriptions[id] != name
                                    }
                                if (changed.isNotEmpty()) graph.library.updateChannelNames(changed)
                            }
                            progress[route] =
                                update.checked.toFloat() / update.total.coerceAtLeast(1)
                            if (!update.done && update.page === rendered) return@collect
                            rendered = update.page
                            val failed =
                                update.done && update.total > 0 && update.refreshed.isEmpty()
                            val completed = update.done && !failed && !update.rateLimited
                            pages[route] =
                                Results(
                                    videos = update.page.videos,
                                    stats = update.page.stats,
                                    loading = !update.done,
                                    refreshing = !update.done,
                                    failed = failed,
                                    limited = update.rateLimited,
                                    updatedMs =
                                        if (completed) System.currentTimeMillis()
                                        else cached.updatedMs,
                                    coverage =
                                        if (completed) FeedCoverage(update.refreshed, update.total)
                                        else cached.coverage,
                                )
                        }
                }
                val result = get(route)
                if (route.page != Page.GROUP && !result.failed && !result.limited) {
                    withContext(Dispatchers.IO) { disk.write(live, result, filter) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                pages[route] =
                    get(route)
                        .copy(
                            loading = false,
                            refreshing = false,
                            extending = false,
                            failed = true,
                            limited = e is RateLimitedException,
                        )
            }
        }
    }

    fun more(route: Route) {
        val old = get(route)
        val token = old.next ?: return
        if (old.loading || old.extending) return
        pages[route] = old.copy(extending = true)
        jobs[route] = scope.launch {
            try {
                val next = graph.youtube.more(token, old.videos.mapTo(hashSetOf()) { it.id })
                ensureActive()
                pages[route] = old.extend(next)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                pages[route] = old.copy(failed = true, limited = e is RateLimitedException)
            }
        }
    }
}
