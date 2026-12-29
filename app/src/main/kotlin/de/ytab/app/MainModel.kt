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
import de.ytab.playback.Playback
import de.ytab.playback.TempoPreview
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
            Options(searchHistory = false, searchAsYouType = false),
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
    internal var preview by mutableStateOf<VideoPreview?>(null)
        private set
    private var showingPlayer by mutableStateOf(false)
    var expanded: Boolean
        get() = showingPlayer
        set(value) {
            if (!value && preview != null) {
                preview = null
                detailRequest?.cancel()
                detailsLoading = false
            }
            showingPlayer = value
        }
    var full by mutableStateOf(false)
    val query = TextFieldState()
    internal var shareTarget by mutableStateOf<ShareTarget?>(null)
    var saveTo by mutableStateOf<Video?>(null)
    var removeSaved by mutableStateOf<Video?>(null)
    internal var downloadId by mutableStateOf<String?>(null)
    internal val castPicker =
        CastPickerState(graph.playback, viewModelScope, { expanded }, { preview }) {
            startPreview(it, autoplay = false)
        }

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

    private val history = mutableStateListOf<Route>()

    internal fun resultsFor(owner: Screen, page: Page) =
        when {
            page.manual -> manualPages[if (page == owner.route.page) owner.route else Route(page)]
            else -> owner.remote
        }

    private var detailRequest: Job? = null
    private val watchPages = WatchPages()
    private val activeOnlineId
        get() = session.value?.state?.value?.takeIf { it.local == null }?.video?.id

    var detailsLoading by mutableStateOf(false)
        private set

    val details get() = watchPages.current?.details

    fun loadDetails(id: String) {
        // The queue may have advanced while this window was stopped.
        val shown = preview?.page ?: session.value?.state?.value ?: return
        if (!expanded || shown.local != null || shown.video?.id != id) return
        if (watchPages.current?.id == id && (details != null || detailRequest?.isActive == true)) return
        detailRequest?.cancel()
        val page = watchPages.select(id, activeOnlineId)
        detailsLoading = page.details == null
        if (!detailsLoading) return
        detailRequest = viewModelScope.launch {
            try {
                val result = graph.youtube.details(id)
                ensureActive()
                page.details = result
                avatars.remember(result.channelId, result.avatar)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The player response still contains the author, view count and description.
            } finally {
                if (watchPages.current === page && isActive) detailsLoading = false
            }
        }
    }

    /** One successful lookup per title, shared by the phone pager and tablet layout. */
    internal suspend fun videoFacts(id: String): VideoFacts? {
        watchPages[id]?.facts?.let { return it }
        return try {
            val result = graph.youtube.videoFacts(id)
            currentCoroutineContext().ensureActive()
            watchPages[id]?.facts = result
            result
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    fun metadata(id: String): VideoDetails? = watchPages[id]?.details

    private var reload: Job? = null
    private var pending: Job? = null
    val canBack
        get() = history.isNotEmpty()

    init {
        (state.remove<Any>("navigation") as? Bundle)?.let { saved ->
            val pages = saved.restoredPages()
            history.addAll(pages.dropLast(1).map { Route(it) })
            screen = Screen(Route(pages.last()))
            if (current.page == Page.SEARCH) {
                val draft = saved.getString("query").orEmpty()
                screen.restoredDraft = draft.trim()
                query.setTextAndPlaceCursorAtEnd(draft)
            }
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
                    watchPages.retain(activeOnlineId, preview?.video?.id)
                    if (detailsLoading && watchPages.current == null) {
                        detailRequest?.cancel()
                        detailsLoading = false
                    }
                    // Android can stop playback while this screen is in the background.
                    if (item.video == null && preview == null && session.value?.state?.value?.video == null) {
                        full = false
                        expanded = false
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
        if (remember) {
            // Returning from a preview's channel should show the results that opened it.
            val from =
                if (
                    current.page == Page.SEARCH && route.page == Page.CHANNEL &&
                        screen.searchTerm == query.text.toString().trim()
                ) current.copy(key = screen.searchTerm)
                else current
            history.recordDeparture(from, route)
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
            full -> {
                val player = session.value
                if (preview == null && app.resources.configuration.smallestScreenWidthDp < 600)
                    player?.takeUnless { it.cast.active }?.pauseLocal()
                full = false
            }
            expanded -> if (preview != null || session.value?.previousVideo() != true) expanded = false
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
        val term = screen.searchTerm
        if (route.page != Page.PLAYLIST && (route.page != Page.SEARCH || term.isBlank())) return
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
                    if (route.page == Page.SEARCH) yt.search(term, route.duration)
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
        if (current.page != Page.SEARCH) {
            navigate(Route(Page.SEARCH, term))
            return
        }
        if (term != query.text.toString()) query.setTextAndPlaceCursorAtEnd(term)
        screen.restoredDraft = null
        screen.route = current.copy(key = term)
        loadSearch(term)
    }

    private fun loadSearch(term: String) {
        if (!screen.needsSearch(term)) return
        screen.searchTerm = term
        screen.remote = Results()
        refresh(false)
    }

    internal fun previewSearch(owner: Screen, term: String) {
        if (screen === owner && query.text.toString().trim() == term && !expanded)
            loadSearch(term)
    }

    internal fun cancelSearchPreview(owner: Screen) {
        if (screen !== owner || owner.searchTerm == current.key) return
        if (results.loading || results.extending) {
            reload?.cancel()
            if (results.loading) {
                owner.searchTerm = ""
                owner.remote = Results()
            } else owner.remote = results.copy(extending = false)
        }
    }

    internal fun changeSearchDuration(duration: SearchDuration) {
        if (current.page != Page.SEARCH || duration == current.duration) return
        screen.route = current.copy(duration = duration)
        // A different draft may still be waiting for its debounce interval.
        if (screen.searchTerm != query.text.toString().trim()) screen.searchTerm = ""
        screen.remote = Results()
        refresh(false)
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
                portrait = link.short,
            )
        else link.playlistId?.let { navigate(Route(Page.PLAYLIST, it, remote = it)) }
        return true
    }

    fun play(
        video: Video,
        background: Boolean = false,
        offset: Long? = null,
        portrait: Boolean = false,
    ) {
        castPicker.close()
        pending?.cancel()
        pending = viewModelScope.launch {
            val autoplay = background || graph.settings.currentOptions().autoPlay
            val player = session.filterNotNull().first()
            val active = player.state.value
            val choice = active.selectVideo(video, offset, background, player.cast.active)
            preview = if (choice == VideoSelection.Inspect) VideoPreview(video, offset, portrait) else null
            when (choice) {
                VideoSelection.Inspect -> Unit
                VideoSelection.ShowCurrent -> if (background) player.playInBackground()
                VideoSelection.Open ->
                    player.open(video, offset, background, autoplay = autoplay, portrait = portrait)
            }
            full = false
            expanded = !background
        }
    }

    /** An explicit action starts the inspected title. Audio mode keeps the open page in place. */
    internal fun startPreview(
        selection: VideoPreview,
        background: Boolean = false,
        offset: Long? = selection.offset,
        autoplay: Boolean = true,
    ) {
        if (selection !== preview) return
        val player = session.value ?: return
        pending?.cancel()
        // Android may already have advanced the queue to this title while its page was open.
        val active = player.state.value
        if (autoplay && active.selectVideo(selection.video, offset, background, player.cast.active) ==
            VideoSelection.ShowCurrent
        ) {
            if (background) player.playInBackground()
            else {
                player.mode(false)
                if (!active.wantsPlayback) player.toggle()
            }
        } else {
            player.open(selection.video, offset, background, autoplay = autoplay, portrait = selection.portrait)
        }
        // Keep the inspected page through the outgoing player's final position update.
        preview = null
    }

    fun playPlaylist(background: Boolean) = withPlaylist { initial ->
        castPicker.close()
        preview = null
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
            watchPages.retain(null, null)
            detailsLoading = false
            castPicker.close()
            full = false
            preview = null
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

    fun setTempo(value: TempoPreview, player: Playback? = session.value) = viewModelScope.launch {
        var saved = false
        try {
            player?.previewTempo(value)
            graph.settings.setTempo(value.speed, value.pitch)
            saved = true
        } catch (_: java.io.IOException) {
            message = app.getString(R.string.failed)
        } finally {
            player?.finishTempo(value, committed = saved)
        }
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
                            graph.backup.export {
                                requireNotNull(app.contentResolver.openOutputStream(uri, "wt"))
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
