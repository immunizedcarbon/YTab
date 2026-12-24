@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.app

import android.app.Application
import android.net.Uri
import android.os.Bundle
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import de.ytab.core.*
import de.ytab.playback.ErrorKind
import de.ytab.playback.LocalMedia
import de.ytab.playback.NowPlaying
import de.ytab.playback.Phase
import de.ytab.youtube.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class Results(
    val videos: List<Video> = emptyList(),
    val loading: Boolean = false,
    val refreshing: Boolean = false,
    val updatedMs: Long = 0L,
    val coverage: FeedCoverage? = null,
    val failed: Boolean = false,
    val limited: Boolean = false,
    val localItems: List<PlaylistItem> = emptyList(),
    val next: PageToken? = null,
    val extending: Boolean = false,
    val stats: Map<String, VideoStats> = emptyMap(),
    val playlists: List<ChannelPlaylist> = emptyList(),
    val matches: List<ChannelMatch> = emptyList(),
)

@OptIn(ExperimentalCoroutinesApi::class)
class MainModel(private val app: Application, state: SavedStateHandle) : AndroidViewModel(app) {
    val graph = (app as YTab).container
    private val dao = graph.library

    private fun <T> Flow<T>.state(initial: T) =
        stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), initial)

    // Keep search text out of saved state until the user's actual setting has arrived.
    val options =
        graph.settings.options.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            Options(searchHistory = false),
        )
    internal val progress = VisibleProgress(dao)
    val groups = graph.groups.observe().onStart { graph.settings.ready() }.state(emptyMap())

    fun editGroup(previous: String?, name: String?, ids: Set<String>) = viewModelScope.launch {
        try {
            graph.settings.ready()
            if (graph.groups.edit(previous, name, ids)) manualPages.invalidateGroup(previous)
            else message = app.getString(R.string.group_changed)
        } catch (_: java.io.IOException) {
            message = app.getString(R.string.group_changed)
        }
    }

    // SQLite NOCASE folds only ASCII. Keep mixed-case Cyrillic names together as well.
    val channels =
        dao.channels()
            .map { rows ->
                rows.sortedWith(
                    compareBy(String.CASE_INSENSITIVE_ORDER, Subscription::name).thenBy { it.id }
                )
            }
            .flowOn(Dispatchers.Default)
            .state(emptyList())
    internal val avatars = ChannelImages(graph)
    val saved = dao.saved().state(emptyList())
    val savedIds = dao.savedIds().map { it.toSet() }.state(emptySet())
    val unavailableIds = dao.unavailableIds().map { it.toSet() }.state(emptySet())
    val lists =
        dao.shelves()
            .map { rows ->
                rows.mapIndexed { index, shelf ->
                    if (shelf.name.hasVisibleName()) shelf
                    else shelf.copy(name = app.getString(R.string.unnamed_list, index + 1))
                }
            }
            .state(emptyList())
    private val historyLimit = MutableStateFlow(100)
    val visits = historyLimit.flatMapLatest { limit ->
        dao.history(limit + 1).map { rows -> rows.take(limit) to (rows.size > limit) }
    }

    fun moreHistory() {
        historyLimit.update { it + 100 }
    }

    val queries = dao.recentQueries()
    val transfers = dao.transfers().state(emptyList())
    val session = graph.playback.session
    val playing = session.flatMapLatest { it?.state ?: flowOf(NowPlaying()) }.state(NowPlaying())
    var expanded by mutableStateOf(false)
    var full by mutableStateOf(false)
    val query = TextFieldState()
    internal var shareTarget by mutableStateOf<ShareTarget?>(null)
    var saveTo by mutableStateOf<Video?>(null)
    var removeSaved by mutableStateOf<Video?>(null)
    internal var downloadId by mutableStateOf<String?>(null)
    internal val castPicker = CastPickerState(graph.playback, viewModelScope) { expanded }

    var message by mutableStateOf<String?>(null)
    internal var screen by mutableStateOf(Screen(Route(Page.LIVE)))
        private set

    val current
        get() = screen.route

    internal val channelPages
        get() = requireNotNull(screen.channel)

    internal var returning = false
        private set

    private val manualPages = ManualPages(graph, viewModelScope, app)
    val feedProgress
        get() = manualPages.progress(current)

    val results
        get() = resultsFor(screen, current.page)

    // Keep the entry destination and a bounded history, including settled main tabs.
    private val history = mutableStateListOf<Route>()

    internal fun resultsFor(owner: Screen, page: Page) =
        when {
            page.manual -> manualPages[if (page == owner.route.page) owner.route else Route(page)]
            else -> owner.remote
        }

    private var detailRequest: Job? = null
    private var cachedFacts: Pair<String, VideoFacts>? = null
    private var detailId: String? = null
    var detailsLoading by mutableStateOf(false)
        private set

    var details by mutableStateOf<VideoDetails?>(null)
        private set

    fun loadDetails(id: String) {
        if (detailId == id && (details != null || detailRequest?.isActive == true)) return
        detailRequest?.cancel()
        detailId = id
        details = null
        detailsLoading = true
        detailRequest = viewModelScope.launch {
            try {
                val result = graph.youtube.details(id)
                ensureActive()
                details = result
                avatars.remember(result.channelId, result.avatar)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The player response still contains the author, view count and description.
            } finally {
                if (detailId == id && isActive) detailsLoading = false
            }
        }
    }

    /** One successful lookup per title, shared by the phone pager and tablet layout. */
    internal suspend fun videoFacts(id: String): VideoFacts? {
        cachedFacts
            ?.takeIf { it.first == id }
            ?.let {
                return it.second
            }
        return try {
            val result = graph.youtube.videoFacts(id)
            currentCoroutineContext().ensureActive()
            if (detailId == id) cachedFacts = id to result
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    fun metadata(id: String): VideoDetails? = details.takeIf { detailId == id }

    private var reload: Job? = null
    private var pending: Job? = null
    private var restoreVideo = false
    val canBack
        get() = history.isNotEmpty()

    init {
        (state.remove<Any>("navigation") as? Bundle)?.let { saved ->
            val pages = saved.restoredPages()
            history.addAll(pages.dropLast(1).map { Route(it) })
            screen = Screen(Route(pages.last()))
            if (current.page == Page.SEARCH)
                query.setTextAndPlaceCursorAtEnd(saved.getString("query").orEmpty())
        }
        state.setSavedStateProvider("navigation") {
            navigationState(history, current, query.text, options.value.searchHistory)
        }
        viewModelScope.launch { de.ytab.playback.Downloads(app, dao).reconcile() }
        viewModelScope.launch {
            session
                .flatMapLatest { it?.cast?.queueErrors ?: emptyFlow() }
                .collect {
                    message = app.getString(R.string.cast_next_error)
                }
        }
        viewModelScope.launch {
            playing
                .onEach { item ->
                    // Android can stop playback while this screen is in the background.
                    if (item.video == null && session.value?.state?.value?.video == null) {
                        full = false
                        expanded = false
                        restoreVideo = false
                        castPicker.close()
                    }
                }
                .map { item ->
                    val video = item.video ?: return@map null
                    val resolved = item.streams?.video
                    when {
                        (item.phase as? Phase.Failed)?.reason == ErrorKind.Unavailable ->
                            video to true
                        resolved?.id == video.id -> resolved to false
                        else -> null
                    }
                }
                .distinctUntilChanged()
                .filterNotNull()
                .collect { (video, gone) ->
                    if (!gone) dao.refreshStoredVideo(video)
                    dao.setUnavailable(video.id, gone)
                }
        }
        refresh(false)
    }

    fun go(page: Page) = navigate(Route(page))

    fun navigate(route: Route, remember: Boolean = true) {
        if (remember && current != route) {
            if (history.size == HISTORY_LIMIT) history.removeAt(1)
            history.add(current)
        }
        pending?.cancel()
        expanded = false
        full = false
        returning = !remember && current.page != route.page
        if (route.page.isRoot && current.page.isRoot) {
            screen.route = route
        } else {
            screen.channel?.stop()
            val channel =
                if (route.page == Page.CHANNEL)
                    ChannelPages(graph.youtube, viewModelScope, route.key, avatars) {
                        message = app.getString(R.string.error)
                    }
                else null
            screen = Screen(route, channel)
        }
        if (route.page == Page.SEARCH && query.text.toString() != route.key)
            query.setTextAndPlaceCursorAtEnd(route.key)
        refresh(false)
    }

    fun back() {
        pending?.cancel()
        when {
            full -> full = false
            expanded -> expanded = false
            else -> history.removeLastOrNull()?.let { navigate(it, remember = false) }
        }
    }

    fun refresh(force: Boolean = true) {
        val route = current
        if (force && route.page == Page.PLAYLIST && results.extending) return
        if (force && !route.page.manual && results.loading && reload?.isActive == true) return
        reload?.cancel()
        if (route.page.manual) {
            manualPages.load(route, force)
            return
        }
        if (route.page == Page.CHANNEL) {
            channelPages.load(route.tab, force)
            return
        }
        if (route.page != Page.PLAYLIST && (route.page != Page.SEARCH || route.key.isBlank()))
            return
        if (route.page == Page.PLAYLIST && route.remote.isEmpty()) {
            val owner = screen
            owner.remote = Results(loading = true)
            reload = viewModelScope.launch {
                dao.playlistFlow(route.key).collect { items ->
                    owner.remote = Results(videos = items.map { it.clip.video }, localItems = items)
                }
            }
            return
        }
        screen.remote =
            results.copy(loading = true, refreshing = force, failed = false, extending = false)
        reload = viewModelScope.launch {
            try {
                val yt = graph.youtube
                val result =
                    if (route.page == Page.SEARCH) yt.search(route.key)
                    else yt.playlist(route.remote)
                ensureActive()
                if (
                    route.page == Page.PLAYLIST &&
                        route.title.isBlank() &&
                        result.playlistTitle.hasVisibleName()
                )
                    screen.route = route.copy(title = result.playlistTitle)
                screen.remote =
                    Results(
                        result.videos,
                        next = result.next,
                        stats = result.stats,
                        playlists = result.playlists,
                        matches = result.channels,
                    )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (results.videos.isNotEmpty())
                    message =
                        app.getString(
                            if (e is RateLimitedException) R.string.rate_limit else R.string.error
                        )
                screen.remote =
                    results.copy(
                        loading = false,
                        refreshing = false,
                        failed = true,
                        limited = e is RateLimitedException,
                    )
            }
        }
    }

    fun more() {
        if (current.page.manual) return manualPages.more(current)
        val token = results.next ?: return
        if (results.loading || results.extending) return
        screen.remote = results.copy(extending = true)
        reload = viewModelScope.launch {
            try {
                val page = graph.youtube.more(token)
                ensureActive()
                screen.remote = results.extend(page, playlist = current.page == Page.PLAYLIST)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                screen.remote = results.copy(extending = false)
                message = app.getString(R.string.error)
            }
        }
    }

    fun search(text: String = query.text.toString()) {
        val term = text.trim()
        if (term.isEmpty() || acceptLink(term)) return
        viewModelScope.launch {
            if (graph.settings.currentOptions().searchHistory)
                dao.addSearches(listOf(SearchEntry(term, System.currentTimeMillis())))
        }
        navigate(Route(Page.SEARCH, term), current.page != Page.SEARCH)
    }

    fun acceptLink(text: String): Boolean {
        val link =
            text.take(8192).split(Regex("\\s+")).firstNotNullOfOrNull(YoutubeLinks::parse)
                ?: return false
        link.channelId?.let {
            navigate(Route(Page.CHANNEL, it))
            return true
        }
        val id = link.videoId
        if (id != null)
            play(
                Video(id, app.getString(R.string.video_link)),
                offset = link.startMs.takeIf { it > 0 },
            )
        else link.playlistId?.let { navigate(Route(Page.PLAYLIST, it, remote = it)) }
        return true
    }

    fun play(video: Video, background: Boolean = false, offset: Long? = null) {
        castPicker.close()
        pending?.cancel()
        restoreVideo = false
        pending = viewModelScope.launch {
            val autoplay = background || graph.settings.currentOptions().autoPlay
            session
                .filterNotNull()
                .first()
                .open(video, offset, background, queue = emptyList(), autoplay = autoplay)
            full = false
            expanded = !background
        }
    }

    fun playPlaylist(background: Boolean) = withPlaylist { initial ->
        castPicker.close()
        restoreVideo = false
        full = false
        session
            .filterNotNull()
            .first()
            .open(
                initial.videos.first(),
                audioOnly = background,
                queue = initial.videos.drop(1),
                continuation = initial.next,
            )
        expanded = !background
    }

    internal fun withPlaylist(action: suspend (Results) -> Unit) {
        val initial = screen.remote
        if (
            current.page != Page.PLAYLIST ||
                initial.videos.isEmpty() ||
                initial.loading ||
                initial.extending
        )
            return
        pending?.cancel()
        pending = viewModelScope.launch {
            try {
                action(initial)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                message =
                    app.getString(
                        if (e is RateLimitedException) R.string.rate_limit
                        else R.string.playlist_failed
                    )
            }
        }
    }

    fun playDownload(file: Transfer, background: Boolean) {
        pending?.cancel()
        pending = viewModelScope.launch {
            val uri = withContext(Dispatchers.IO) { file.localUri(app) }
            if (uri == null) {
                message = app.getString(R.string.missing_download)
                return@launch
            }
            val video = dao.clip(file.videoId)?.video ?: Video(file.videoId, file.title)
            val media = if (file.videoItag == null) LocalMedia.Audio else LocalMedia.Video
            val player = session.filterNotNull().first()
            detailRequest?.cancel()
            detailId = null
            details = null
            detailsLoading = false
            castPicker.close()
            restoreVideo = false
            full = false
            player.openDownload(video, uri, media, background)
            expanded = !background
        }
    }

    var checkingOnline by mutableStateOf<String?>(null)
        private set

    fun checkOnline(id: String) {
        if (checkingOnline != null) return
        checkingOnline = id
        viewModelScope.launch {
            val available =
                try {
                    graph.youtube.available(id)
                } catch (e: VideoAccessException) {
                    message = app.getString(e.reason.messageId)
                    return@launch
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } finally {
                    checkingOnline = null
                }
            if (available != null) dao.setUnavailable(id, !available)
            message =
                app.getString(
                    when (available) {
                        true -> R.string.available_online
                        false -> R.string.video_unavailable
                        null -> R.string.online_unknown
                    }
                )
        }
    }

    fun enqueue(video: Video) = viewModelScope.launch {
        val player = session.filterNotNull().first()
        if (player.state.value.video == null) play(video) else player.enqueue(video)
    }

    fun backgroundIfPlaying() {
        val player = session.value ?: return
        val item = player.state.value
        if (
            !player.cast.active &&
                !castPicker.connecting &&
                !item.audioOnly &&
                item.video != null &&
                item.wantsPlayback &&
                item.phase != Phase.Ended &&
                item.phase !is Phase.Failed
        ) {
            restoreVideo = true
            player.mode(true)
        }
    }

    fun returnFromBackground() {
        if (restoreVideo && !castPicker.connecting) session.value?.mode(false)
        restoreVideo = false
    }

    fun channel(video: Video) {
        if (video.channelId.isNotBlank())
            navigate(Route(Page.CHANNEL, video.channelId, video.channel))
    }

    fun channelTab(tab: ChannelTab) {
        if (current.page == Page.CHANNEL && current.tab != tab)
            screen.route = current.copy(tab = tab)
    }

    fun toggleSubscription(id: String, name: String, avatar: String) = viewModelScope.launch {
        if (id.isBlank()) return@launch
        graph.settings.ready()
        if (channels.value.any { it.id == id }) dao.unsubscribe(id)
        else dao.subscribe(listOf(Subscription(id, name, avatar)))
        manualPages.invalidateFeeds()
    }

    fun unsubscribe(id: String) = viewModelScope.launch {
        graph.settings.ready()
        dao.unsubscribe(id)
        manualPages.invalidateFeeds()
    }

    fun changeBookmark(video: Video, saved: Boolean) {
        if (saved) setSaved(video, true) else removeSaved = video
    }

    fun setSaved(video: Video, saved: Boolean) = viewModelScope.launch {
        if (dao.setSaved(video, saved)) {
            val item = session.value?.state?.value
            if (
                item?.video?.id == video.id &&
                    (item.phase as? Phase.Failed)?.reason == ErrorKind.Unavailable
            )
                dao.setUnavailable(video.id, true)
        }
    }

    fun setTempo(speed: Float, pitch: Float) = viewModelScope.launch {
        graph.settings.setTempo(speed, pitch)
    }

    fun setting(name: String, value: Any) = viewModelScope.launch {
        graph.settings.update(name, value)
        when (name) {
            "ytab_live_country",
            "ytab_live_language" -> manualPages.invalidateLive()
            "ytab_feed_events" -> manualPages.invalidateFeeds()
        }
    }

    /** Resolving a download must never replace the active video, cast session or queue. */
    internal suspend fun downloadOptions(id: String): DownloadOptions {
        val player = session.filterNotNull().first()
        val now = player.state.value
        if (now.streams?.video?.id == id) return now.downloadOptions()
        val streams =
            try {
                graph.youtube.resolve(id)
            } catch (e: VideoUnavailableException) {
                dao.setUnavailable(id, true)
                throw e
            }
        return DownloadOptions(streams, player.availableQualities(streams))
    }

    fun download(streams: Streams, audio: Track, video: Track?) = viewModelScope.launch {
        downloadId = null
        try {
            de.ytab.playback.Downloads(app, dao).add(streams, audio, video)
            go(Page.DOWNLOADS)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = app.getString(R.string.error)
        }
    }

    fun backup(uri: Uri?, export: Boolean) {
        if (uri == null) return
        viewModelScope.launch {
            try {
                val stats =
                    withContext(Dispatchers.IO) {
                        if (export)
                            requireNotNull(app.contentResolver.openOutputStream(uri, "wt")).use {
                                graph.backup.export(it)
                            }
                        else
                            requireNotNull(app.contentResolver.openInputStream(uri)).use {
                                graph.backup.restore(it)
                            }
                    }
                if (!export) {
                    manualPages.invalidateFeeds()
                    manualPages.invalidateLive()
                }
                message =
                    app.getString(
                        R.string.backup_ok,
                        stats.subscriptions,
                        stats.playlists,
                        stats.history,
                        stats.saved,
                    )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = app.getString(R.string.backup_error)
            }
        }
    }
}
