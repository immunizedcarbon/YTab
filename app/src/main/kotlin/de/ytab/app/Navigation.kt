package de.ytab.app

import android.os.Bundle
import androidx.compose.runtime.*
import de.ytab.youtube.ChannelTab
import de.ytab.youtube.YoutubeLinks

enum class Page(val title: Int) {
    LIVE(R.string.live),
    FEED(R.string.feed),
    SUBSCRIPTIONS(R.string.subscriptions),
    LISTS(R.string.playlists),
    SAVED(R.string.saved_videos),
    HISTORY(R.string.history),
    DOWNLOADS(R.string.downloads),
    SETTINGS(R.string.settings),
    ABOUT(R.string.about),
    DONATE(R.string.donate),
    MODULES(R.string.modules),
    LICENSES(R.string.licenses),
    SEARCH(R.string.search_short),
    CHANNEL(R.string.subscriptions),
    PLAYLIST(R.string.playlists),
    QUEUE(R.string.queue),
    GROUP(R.string.groups),
}

internal val Page.isRoot
    get() = ordinal <= Page.SAVED.ordinal

/** An outgoing page retains its own data until its transition finishes. */
internal class Screen(route: Route, val channel: ChannelPages? = null) {
    var route by mutableStateOf(route)
    var remote by mutableStateOf(Results())
}

data class Route(
    val page: Page,
    val key: String = "",
    val title: String = "",
    val remote: String = "",
    val tab: ChannelTab = ChannelTab.VIDEOS,
)

internal const val HISTORY_LIMIT = 12

// The main tabs share a single destination. Only pages opened on top of it push a route.
internal fun MutableList<Route>.recordDeparture(current: Route, target: Route) {
    if (target.page.isRoot) clear()
    else if (current != target) {
        if (size == HISTORY_LIMIT) removeAt(1)
        add(current)
    }
}

// Restore only self-contained pages. A route key may be a search, a private group or an online ID.
private val standalonePages =
    setOf(
        Page.HISTORY,
        Page.DOWNLOADS,
        Page.SETTINGS,
        Page.ABOUT,
        Page.DONATE,
        Page.MODULES,
        Page.LICENSES,
    )
private val Page.restorable
    get() = isRoot || this in standalonePages

internal fun navigationState(
    history: List<Route>,
    current: Route,
    query: CharSequence,
    rememberSearch: Boolean,
) =
    Bundle().apply {
        val pages = ArrayList<String>()
        for (route in history + current) {
            val page = route.page
            if (page.isRoot) pages.clear()
            if (page.restorable && pages.lastOrNull() != page.name) pages.add(page.name)
        }
        if (current.page == Page.SEARCH) {
            pages.add(Page.SEARCH.name)
            // The text is a draft after restoration. Never submit it or save a pasted URL
            // automatically.
            if (rememberSearch && query.length in 1..512 && !query.contains("://")) {
                val text = query.toString()
                if (text.split(Regex("""\s+""")).none { YoutubeLinks.parse(it) != null })
                    putString("query", text)
            }
        }
        putStringArray("pages", pages.toTypedArray())
    }

internal fun Bundle.restoredPages(): List<Page> =
    getStringArray("pages")
        .orEmpty()
        .takeLast(HISTORY_LIMIT + 1)
        .mapNotNull { name ->
            Page.entries.find { it.name == name && (it.restorable || it == Page.SEARCH) }
        }
        .let { it.drop(it.indexOfLast(Page::isRoot).coerceAtLeast(0)) }
        .ifEmpty { listOf(Page.LIVE) }
