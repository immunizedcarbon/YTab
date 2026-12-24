package de.ytab.app

import androidx.compose.runtime.*
import de.ytab.youtube.*
import kotlinx.coroutines.*

internal fun Results.extend(page: VideoPage, playlist: Boolean = false): Results {
    val all = videos + page.videos
    val joined = if (playlist) all else all.distinctBy { it.id }
    val lists = (this.playlists + page.playlists).distinctBy { it.id }
    val matches = (this.matches + page.channels).distinctBy { it.id }
    val next =
        page.next.takeIf {
            joined.size > this.videos.size ||
                lists.size > this.playlists.size ||
                matches.size > this.matches.size
        }
    return copy(
        videos = joined,
        next = next,
        extending = false,
        failed = false,
        limited = false,
        stats = this.stats + page.stats,
        playlists = lists,
        matches = matches,
    )
}

/** Own only the current channel. Each tab keeps its items and pagination while the pager moves. */
internal class ChannelPages(
    private val youtube: Youtube,
    private val scope: CoroutineScope,
    private var id: String?,
    private val avatars: ChannelImages,
    private val error: () -> Unit,
) {
    private val pages = mutableStateMapOf<ChannelTab, Results>()
    private val work = mutableMapOf<ChannelTab, Job>()
    private var aboutJob: Job? = null
    var about by mutableStateOf<ChannelAbout?>(null)
        private set

    var aboutFailed by mutableStateOf(false)
        private set

    var unavailable by mutableStateOf(false)
        private set

    var info by mutableStateOf<ChannelInfo?>(null)
        private set

    operator fun get(tab: ChannelTab) = pages[tab] ?: Results(loading = true)

    fun hasRequested(tab: ChannelTab) = tab in pages

    fun stop() {
        id = null
        work.values.forEach { it.cancel() }
        work.clear()
        aboutJob?.cancel()
    }

    fun loadAbout(refresh: Boolean = false) {
        val source = info ?: return
        if (
            id == null ||
                !source.hasAboutPage ||
                aboutJob?.isActive == true ||
                !refresh && (about != null || aboutFailed)
        )
            return
        aboutFailed = false
        aboutJob = scope.launch {
            try {
                val result = youtube.about(source)
                ensureActive()
                about = result
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                aboutFailed = true
            }
        }
    }

    fun load(tab: ChannelTab, refresh: Boolean = false, more: Boolean = false) {
        val channel = id ?: return
        if (refresh) unavailable = false
        val old = pages[tab] ?: Results()
        if (work[tab]?.isActive == true || (!refresh && !more && hasRequested(tab))) return
        val token = if (more) old.next ?: return else null
        pages[tab] = old.copy(loading = !more, extending = more, failed = false)
        work[tab] = scope.launch {
            try {
                if (token == null) {
                    val response = youtube.channelInfo(channel, tab, info)
                    ensureActive()
                    if (info == null || refresh) {
                        aboutJob?.cancel()
                        about = null
                        aboutFailed = false
                        info = response
                    }
                    val page = response.page
                    pages[tab] =
                        Results(
                            page.videos,
                            stats = page.stats,
                            next = page.next,
                            playlists = page.playlists,
                        )
                    if (response.id == channel) avatars.remember(channel, response.avatar)
                } else {
                    val page = youtube.more(token)
                    ensureActive()
                    pages[tab] = old.extend(page)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: ChannelUnavailableException) {
                ensureActive()
                pages[tab] = old.copy(failed = true)
                if (info == null || refresh) {
                    info = null
                    unavailable = true
                }
            } catch (e: Exception) {
                ensureActive()
                val empty = old.playlists.isEmpty() && old.videos.isEmpty()
                pages[tab] = old.copy(failed = empty, limited = e is RateLimitedException)
                if (!empty) error()
            }
        }
    }
}
