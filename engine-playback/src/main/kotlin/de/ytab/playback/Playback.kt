@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.net.Uri
import androidx.media3.common.*
import androidx.media3.common.TrackSelectionParameters.AudioOffloadPreferences
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import de.ytab.cast.QueueStart
import de.ytab.core.*
import de.ytab.youtube.PageToken
import de.ytab.youtube.Streams
import de.ytab.youtube.Track
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Keep the initial request across failed lookups. A replacement source uses the current position. */
internal suspend fun Streams.startPosition(current: NowPlaying, resume: suspend () -> Long?): Long? =
    when {
        current.streams == null && current.explicitStart -> current.position
        live -> null
        current.streams != null -> current.position
        else -> resume() ?: current.position
    }

// Loss of app access during backoff defers the already budgeted retry. Preserve any pause
// or headset removal that occurred while waiting.
internal fun NowPlaying.afterRetryDelay(online: Boolean): NowPlaying =
    if (phase is Phase.Recovering && !online) copy(phase = Phase.WaitingForNetwork) else this

/** Check power, metering and temperature at most once per automatic selection. */
internal inline fun List<Track>.initialPicture(height: Int, mayPreload: () -> Boolean): Track? {
    if (isEmpty()) return null
    val cap = if (height > 0) height else if (mayPreload()) 1080 else 720
    return firstOrNull { it.height <= cap } ?: last()
}

class Playback
internal constructor(
    val player: ExoPlayer,
    private val deps: PlaybackDependencies,
    private val device: Device,
    private val scope: CoroutineScope,
    mediaSession: MediaSession,
    private val endpoint: QueuePlayer,
    private val audioRoute: AudioRoute,
) : Player.Listener {
    private val sources = Sources(deps.cache.factory, deps.youtube.dataSourceFactory(), deps.files)
    private val current = MutableStateFlow(NowPlaying())
    val state = current.asStateFlow()
    private val localMute = MutableStateFlow(player.volume == 0f)
    val muted = localMute.asStateFlow()
    private val now
        get() = current.value

    val cast = CastPlayback(this, deps, scope, mediaSession)
    private val trail = VideoTrail()
    private val queueLoader = QueueLoader(scope, state, ::updateQueue)
    private val budget = Recovery()
    private val estimator = Throughput()
    private var resolveJob: Job? = null
    private var progressJob: Job? = null
    private val preload =
        PlaybackPreload(scope, deps.youtube::resolve, deps.cache::preload) { audio ->
            if (now.audioOnly && now.audio == audio) current.update { it.copy(filled = true) }
        }
    private var visit: WatchProgress.Visit? = null
    private val playbackOptions = PlaybackOptions()
    private var options = Options()
    private var ladder = emptyList<Track>()
    private var requestedAudio: Track? = null
    private var manualHeight: Int? = null
    private var preferLiveDash = true
    private var videoVisible = true
    private val videoDisabled
        get() = now.disableVideo(videoVisible, preferLiveDash)
    private val liveWindow by lazy(LazyThreadSafetyMode.NONE) { Timeline.Window() }
    private var liveClock = LiveClock()
    private var startWhenReady: Boolean
        get() = now.wantsPlayback
        set(value) {
            if (value != now.wantsPlayback) current.update { it.copy(wantsPlayback = value) }
        }

    fun mayPrefetch() = device.mayPrefetch()

    init {
        player.addListener(this)
        scope.launch { deps.settings.options.collect(::applyOptions) }
    }

    private suspend fun refreshOptions() {
        val latest = deps.settings.currentOptions()
        currentCoroutineContext().ensureActive()
        applyOptions(latest)
    }

    private fun applyOptions(saved: Options) = useOptions(playbackOptions.update(saved))

    fun previewTempo(value: TempoPreview) = useOptions(playbackOptions.listen(value))

    fun finishTempo(value: TempoPreview, committed: Boolean = false) {
        playbackOptions.finish(value, committed)?.let(::useOptions)
    }

    private fun useOptions(updated: Options) {
        if (!scope.isActive) return
        val old = options
        options = updated
        val tempoChanged = old.speed != updated.speed || old.pitch != updated.pitch
        if (tempoChanged) applyTempo()
        if (
            now.audioOnly &&
                (old.skipSilence != updated.skipSilence ||
                    now.allowAudioOffload(old) != now.allowAudioOffload(updated)) ||
                now.streams?.live == true && manualHeight == null && old.height != updated.height
        )
            configureAudio()
        if (old.preloadAudio != updated.preloadAudio) refreshPreload()
    }

    override fun onVolumeChanged(volume: Float) {
        localMute.value = volume == 0f
    }

    fun toggleMute() {
        if (!cast.active) player.volume = if (player.volume == 0f) 1f else 0f
    }

    private fun applyTempo() {
        player.playbackParameters =
            PlaybackParameters(if (now.speedHeld) 2f else options.speed, options.pitch)
    }

    /**
     * Releasing the gesture always restores the current preferences, even after an interruption.
     */
    fun holdSpeed(held: Boolean) {
        if (held == now.speedHeld || held && (cast.active || now.video == null)) return
        current.update { it.copy(speedHeld = held) }
        applyTempo()
        if (now.audioOnly) configureAudio()
    }

    private fun trackProgress() = scope.launch {
        var seconds = 0
        while (isActive) {
            delay(1000)
            if (!player.isPlaying) {
                if (
                    cast.active ||
                        now.streams?.live != true ||
                        player.playbackState != Player.STATE_READY
                )
                    break
                // The live edge keeps moving while paused, even between playlist refreshes.
                snapshot()
                continue
            }
            snapshot()
            seconds++
            budget.onProgress(now.streams?.live == true, seconds)
            if (seconds % 5 == 0) save()
            if (seconds % 15 == 0) adjust()
        }
    }

    fun open(
        video: Video,
        offset: Long? = null,
        audioOnly: Boolean = false,
        queue: List<Video> = emptyList(),
        autoplay: Boolean = true,
        continuation: PageToken? = null,
        portrait: Boolean = false,
    ) {
        if (audioOnly || !canNavigateVideos) trail.clear()
        else trail.open(now, video, queueLoader.cursor)
        queueLoader.reset(continuation?.let { deps.youtube.playlistPages(it)::next })
        start(video, offset, audioOnly, queue, autoplay, portrait)
    }

    private fun start(
        video: Video,
        offset: Long? = null,
        audioOnly: Boolean = now.audioOnly,
        queue: List<Video> = now.queue,
        autoplay: Boolean = true,
        portrait: Boolean = false,
    ) {
        val cached = preload.forVideo(video.id)
        reset(video, offset, audioOnly, queue, autoplay, portrait = portrait)
        resolve(cached = cached)
    }

    private fun reset(
        video: Video,
        offset: Long?,
        audioOnly: Boolean,
        queue: List<Video>,
        autoplay: Boolean,
        local: LocalMedia? = null,
        portrait: Boolean = false,
    ) {
        VideoId(video.id)
        snapshot()
        cast.detach()
        save()
        visit = null
        cancelWork()
        val target =
            NowPlaying(
                video,
                Phase.Resolving,
                position = offset ?: 0,
                explicitStart = offset != null,
                videoAspectRatio = if (portrait) 9f / 16f else 16f / 9f,
                queue = queue,
                queueLoad = queueLoader.status,
                duration = video.durationMs,
                audioOnly = audioOnly,
                wantsPlayback = autoplay,
                local = local,
            )
        endpoint.replacing(target)
        player.pause()
        player.stop()
        player.clearMediaItems()
        budget.reset()
        visit = deps.progress.newVisit()
        manualHeight = null
        preferLiveDash = true
        requestedAudio = null
        current.value = target
    }

    fun openDownload(video: Video, uri: Uri, media: LocalMedia, background: Boolean) {
        val audio = media == LocalMedia.Audio
        val source = sources.download(video, uri, audio)
        trail.clear()
        queueLoader.reset()
        reset(video, null, audio || background, emptyList(), true, media)
        resolveJob = scope.launch {
            refreshOptions()
            val saved = savedPosition(video)
            ensureActive()
            current.update { it.copy(phase = Phase.Preparing, position = saved ?: it.position) }
            configureAudio(reset = true)
            player.setMediaSource(source, now.position)
            preparePlayer()
        }
    }

    private suspend fun savedPosition(video: Video): Long? {
        if (!options.watchHistory) return null
        val position = deps.progress.resume(video.id)
        return position.takeIf { options.watchHistory }
    }

    private fun resolve(wait: Long = 0, cached: Streams? = null) {
        val video = now.video ?: return
        resolveJob?.cancel()
        resolveJob =
            scope.launch(start = CoroutineStart.LAZY) {
                delay(wait)
                // Replacing a failed DASH source must follow Media3's final IDLE callbacks.
                if (cached != null && now.phase == Phase.Preparing) yield()
                try {
                    refreshOptions()
                    if (wait > 0) {
                        current.update { it.afterRetryDelay(device.online) }
                        if (now.phase == Phase.WaitingForNetwork) return@launch
                    }
                    val result = cached ?: deps.youtube.resolve(video.id)
                    ensureActive()
                    val qualities = availableQualities(result)
                    ensureActive()
                    val at = result.startPosition(now) { savedPosition(video) }
                    ensureActive()
                    ladder = device.ladder(qualities, manualHeight ?: options.height)
                    current.update {
                        it.copy(
                            video =
                                if (it.portrait && video.thumbnail.isNotBlank())
                                    result.video.copy(thumbnail = video.thumbnail)
                                else result.video,
                            streams = result,
                            position = at ?: 0L,
                            duration = result.video.durationMs,
                            qualities = qualities,
                        )
                    }
                    prepare(at = at)
                    queueLoader.load()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A late error for the previous item must never mark the new video as removed.
                    ensureActive()
                    recover(e.terminalMediaError() ?: ErrorKind.Source)
                }
            }
        resolveJob?.start()
    }

    private fun prepare(automaticChoice: Track? = null, at: Long? = now.position) {
        val streams = now.streams ?: return
        if (streams.live) liveClock = LiveClock(startAtDefault = at == null)
        val audio = streams.audio.matchingAudio(requestedAudio)
        val subtitle =
            now.subtitle?.takeIf { id -> !streams.live && streams.subtitles.any { it.id == id } }
        val height = manualHeight ?: options.height
        val video =
            when {
                now.audioOnly -> null
                automaticChoice != null -> automaticChoice
                else -> ladder.initialPicture(height, device::mayPrefetch)
            }
        preload.reset()
        current.update {
            it.copy(
                audio = audio,
                picture = video,
                videoAspectRatio =
                    if (video != null && video.width > 0 && video.height > 0)
                        video.width.toFloat() / video.height
                    else it.videoAspectRatio,
                subtitle = subtitle,
                audioChoices = streams.audioChoices(audio),
                subtitleChoices =
                    if (streams.live || now.audioOnly) emptyList()
                    else streams.captionChoices(subtitle),
                liveOffsetMs = null,
                atLiveEdge = true,
                dvr = false,
                phase = Phase.Preparing,
                filled = false,
                automatic = height == 0,
            )
        }
        configureAudio(reset = true)
        val source =
            sources.create(streams, audio, video, now.audioOnly, now.subtitle, preferLiveDash)
        if (at == null) player.setMediaSource(source) else player.setMediaSource(source, at)
        preparePlayer()
        refreshPreload()
    }

    private fun preparePlayer() {
        // Screen-off playback needs a CPU wake lock. Local files never need a Wi-Fi lock.
        player.setWakeMode(if (now.local == null) C.WAKE_MODE_NETWORK else C.WAKE_MODE_LOCAL)
        // The resolver or history lookup may finish before a queued device callback arrives.
        if (startWhenReady) audioRoute.check()
        player.playWhenReady = startWhenReady
        player.prepare()
    }

    private fun configureAudio(reset: Boolean = false) {
        val skipSilence = !cast.active && now.skipSilence(options)
        player.skipSilenceEnabled = skipSilence
        val offload = now.allowAudioOffload(options)
        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .apply {
                    if (reset) {
                        clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                        clearOverridesOfType(C.TRACK_TYPE_TEXT)
                    }
                }
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, now.subtitle == null || now.audioOnly)
                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, videoDisabled)
                // Manifest playback uses Media3 adaptation. Clear its height cap on the next VOD.
                .setMaxVideoSize(
                    Int.MAX_VALUE,
                    (manualHeight ?: options.height).takeIf { now.streams?.live == true && it > 0 }
                        ?: Int.MAX_VALUE,
                )
                .setAudioOffloadPreferences(
                    AudioOffloadPreferences.Builder()
                        .setAudioOffloadMode(
                            if (offload) AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED
                            else AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_DISABLED
                        )
                        .build()
                )
                .build()
    }

    private fun adjust() {
        if (!videoVisible) return
        val picture = now.adaptivePicture ?: return
        if ((manualHeight ?: options.height) != 0 || picture.bitrate <= 0 || ladder.size < 2) return
        val estimate = device.bandwidthEstimate()
        val ratio = estimator.sample(estimate, BitrateBps(picture.bitrate))
        val buffer = player.totalBufferedDuration / 1000.0
        val hot = device.hot()
        val levels = ladder.filter { it.bitrate > 0 && (!hot || it.height <= 720) }
        if (levels.isEmpty()) return
        val target =
            Bola.select(
                levels.map { it.bitrate },
                buffer,
                device.targetSeconds.toDouble(),
                (picture.bitrate * ratio * .85).toLong(),
            )
        // Progressive sources have no switch points. Reopen only when starvation or heat warrants
        // it.
        if (target < picture.bitrate && (hot || estimator.constrained && buffer < 5))
            prepare(levels.first { it.bitrate == target })
    }

    fun enqueue(video: Video) = updateQueue(now.queue + video)

    fun moreQueue() = queueLoader.load(manual = true)

    fun removeFromQueue(index: Int, expected: Video) {
        if (cast.changingItem || now.queue.getOrNull(index) != expected) return
        updateQueue(now.queue.toMutableList().apply { removeAt(index) })
        queueLoader.load()
    }

    fun moveInQueue(expected: List<Video>, from: Int, to: Int): Boolean {
        if (
            cast.changingItem ||
                expected != now.queue ||
                from !in expected.indices ||
                to !in expected.indices ||
                from == to
        )
            return false
        updateQueue(expected.toMutableList().apply { add(to, removeAt(from)) })
        return true
    }

    private fun updateQueue(queue: List<Video>) {
        val waiting = now.queue.isEmpty() && now.queueLoad == QueueLoad.Loading
        val nextChanged = now.queue.firstOrNull() != queue.firstOrNull()
        current.update { it.copy(queue = queue, queueLoad = queueLoader.status) }
        if (cast.active) cast.queueChanged()
        else if (nextChanged) {
            if (!now.audioOnly) {
                preload.reset()
                refreshPreload()
            }
            if (waiting) advanceAfterEnd()
        }
    }

    internal fun refreshPreload() {
        val active =
            visit != null &&
                !cast.active &&
                player.playWhenReady &&
                player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
                player.currentMediaItem?.mediaId == now.video?.id &&
                (now.audioOnly || videoVisible && player.isPlaying && now.queue.isNotEmpty())
        preload.update(
            if (active) now.preloadPlan(videoVisible, options.preloadAudio, device.preloadAccess())
            else null
        )
    }

    fun next(index: Int = 0, autoplay: Boolean = true) {
        val video = now.queue.getOrNull(index) ?: return
        if (cast.active) cast.next(index, if (autoplay) QueueStart.Play else QueueStart.Pause)
        else {
            if (canNavigateVideos) trail.advance(now, index)
            start(video, queue = now.queue.drop(index + 1), autoplay = autoplay)
        }
    }

    private val canNavigateVideos
        get() = !cast.active && now.local == null && !now.audioOnly

    val hasPreviousVideo
        get() = canNavigateVideos && trail.hasPrevious

    fun previousVideo(): Boolean {
        if (!hasPreviousVideo) return false
        val target = trail.previous(now, queueLoader.cursor) ?: return false
        queueLoader.restore(target.cursor)
        start(target.video, queue = target.queue, autoplay = target.autoplay)
        return true
    }

    fun pauseLocal() {
        startWhenReady = false
        player.pause()
    }

    /** A headset or system command specifies an intent even while no decoder is running. */
    internal fun setPendingPlay(play: Boolean) {
        if (visit == null || cast.active) return
        when (now.phase.pendingCommand(play)) {
            PendingCommand.Pause -> pauseLocal()
            PendingCommand.PlayWhenReady -> startWhenReady = true
            PendingCommand.Retry -> toggle()
            null -> return
        }
    }

    /** Window visibility follows the service across queue advances and pending resolutions. */
    fun setVideoVisible(visible: Boolean) {
        if (videoVisible == visible) return
        videoVisible = visible
        updateLiveRefresh()
        if (cast.active || now.audioOnly || player.currentMediaItem == null) return
        // A visibility change must never rebuild the source or change the audio sink.
        val parameters = player.trackSelectionParameters
        val disabled = videoDisabled
        if (disabled != (C.TRACK_TYPE_VIDEO in parameters.disabledTrackTypes)) {
            if (disabled) current.update { it.copy(renderedFrame = false) }
            player.trackSelectionParameters =
                parameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, disabled).build()
        }
        refreshPreload()
    }

    private fun updateLiveRefresh() {
        val refresh = sources.playlists ?: return
        if (visit == null || player.playbackState == Player.STATE_IDLE || cast.active) return
        val paused = !player.playWhenReady && player.playbackState == Player.STATE_READY
        val defer = paused && now.deferLiveUpdates(videoVisible)
        refresh.defer(defer)
        if (defer) progressJob?.cancel()
        else if (paused && now.streams?.live == true && progressJob?.isActive != true)
            progressJob = trackProgress()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (sources.playlists == null) return
        if (
            events.containsAny(
                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,
                Player.EVENT_TIMELINE_CHANGED,
                Player.EVENT_IS_PLAYING_CHANGED,
            )
        ) updateLiveRefresh()
    }

    fun playInBackground() {
        if (cast.active || now.phase.restricted) return
        startWhenReady = true
        mode(true)
        if (now.phase == Phase.Ended || now.phase is Phase.Failed) toggle()
        else if (player.currentMediaItem != null) player.play()
    }

    fun mode(audio: Boolean) {
        if (cast.active || now.audioOnly == audio || now.local == LocalMedia.Audio) return
        if (audio) trail.clear()
        snapshot()
        preload.reset()
        current.update { it.copy(audioOnly = audio, renderedFrame = false, filled = false) }
        if (
            player.currentMediaItem != null &&
                now.keepSourceForMode(player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO))
        ) {
            // Retain the already selected audio decoder, position and buffered samples.
            configureAudio()
            refreshPreload()
            return
        }
        if (now.canReopenSource) prepare() else configureAudio()
    }

    fun select(height: Int) {
        if (cast.active || height < 0) return
        manualHeight = height
        if (!now.canReopenSource) return
        if (now.streams?.live == true) {
            configureAudio()
            current.update { it.copy(automatic = height == 0) }
            return
        }
        if (height == 0 && now.automatic) return
        if (height > 0 && now.picture?.height == height) {
            if (now.automatic) current.update { it.copy(automatic = false) }
            return
        }
        snapshot()
        ladder = device.ladder(now.qualities, height)
        prepare()
    }

    override fun onTracksChanged(tracks: Tracks) {
        if (cast.active) return
        val streams = now.streams ?: return
        val audio =
            if (now.audio != null && (now.audioOnly || now.picture != null)) now.audioChoices
            else tracks.manifestChoices(C.TRACK_TYPE_AUDIO).map { it.audio() }
        val captions =
            when {
                !streams.live && streams.subtitles.isNotEmpty() -> now.subtitleChoices
                now.audioOnly -> emptyList()
                else -> tracks.manifestChoices(C.TRACK_TYPE_TEXT).map { it.caption() }
            }
        if (audio != now.audioChoices || captions != now.subtitleChoices)
            current.update { it.copy(audioChoices = audio, subtitleChoices = captions) }
    }

    fun selectAudio(id: String) {
        if (cast.active) return
        val choice = now.audioChoices.singleOrNull { it.id == id && !it.selected } ?: return
        if (choice.track != null) {
            requestedAudio = choice.track
            if (!now.canReopenSource) return
            snapshot()
            prepare()
            return
        }
        val group =
            player.currentTracks.manifestChoices(C.TRACK_TYPE_AUDIO).firstOrNull { it.id == id }
                ?: return
        player.trackSelectionParameters =
            player.trackSelectionParameters.buildUpon().setOverrideForType(group.selection).build()
    }

    fun selectSubtitle(id: String?) {
        val streams = now.streams ?: return
        if (cast.active || now.audioOnly || id == now.subtitle) return
        if (!streams.live && streams.subtitles.isNotEmpty()) {
            if (id != null && streams.subtitles.none { it.id == id }) return
            current.update { it.copy(subtitle = id) }
            if (!now.canReopenSource) return
            snapshot()
            prepare()
            return
        }
        val group =
            player.currentTracks.manifestChoices(C.TRACK_TYPE_TEXT).firstOrNull { it.id == id }
        if (id != null && group == null) return
        current.update { it.copy(subtitle = id) }
        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, id == null)
                .apply { if (group != null) setOverrideForType(group.selection) }
                .build()
    }

    fun seekToLive() {
        if (!now.phase.allowsSeeking) return
        if (cast.active || now.streams?.live != true || player.currentMediaItem == null) return
        liveClock = LiveClock()
        player.seekToDefaultPosition()
        snapshot()
    }

    fun seek(position: Long) {
        if (!now.phase.allowsSeeking) return
        val requested =
            if (now.streams?.live == true) {
                if (cast.active || !now.dvr || !player.isCurrentMediaItemSeekable) return
                val behind = now.duration - position.coerceIn(0, now.duration)
                if (behind <= 5_000) return seekToLive()
                // A manifest refresh may have moved the start while the user was dragging.
                snapshot()
                if (!now.dvr) return
                liveClock.manualSeek()
                now.duration - behind
            } else position
        val target =
            PositionMs(requested.coerceIn(0, now.duration.takeIf { it > 0 } ?: Long.MAX_VALUE))
        if (cast.active) return deps.casting.seek(target.value)
        if (now.phase == Phase.Ended && player.currentMediaItem == null) {
            start(now.video ?: return, target.value)
            return
        }
        current.update { it.copy(phase = Phase.Seeking, position = target.value) }
        player.seekTo(target.value)
        if (player.playbackState == Player.STATE_READY) onPlaybackStateChanged(Player.STATE_READY)
    }

    /** Stop local fetching once the receiver confirms LOAD. No second decoder during casting. */
    internal fun beginRemote(streams: Streams) {
        trail.clear()
        cancelWork()
        player.pause()
        player.stop()
        player.clearMediaItems()
        current.update {
            it.copy(
                streams = streams,
                renderedFrame = false,
                buffered = 0,
                filled = false,
                liveOffsetMs = null,
                atLiveEdge = true,
                dvr = false,
                duration = if (streams.live) 0 else it.duration,
            )
        }
        remoteProgress()
    }

    internal fun remoteProgress() {
        val remote = deps.casting
        val playing = remote.playing.value
        val at = remote.position
        val old = now
        current.update { it.withRemoteProgress(playing, at) }
        if (old.playing != playing || old.position / 10000 != at / 10000) save()
    }

    suspend fun availableQualities(streams: Streams) =
        withContext(Dispatchers.Default) { device.qualities(streams.videoOnly) }

    internal fun changeRemote(
        streams: Streams,
        index: Int,
        selected: Track?,
        finished: Boolean,
        qualities: List<Track>,
    ) {
        if (finished && now.duration > 0) current.update { it.copy(position = it.duration) }
        save()
        visit = deps.progress.newVisit()
        manualHeight = null
        preferLiveDash = true
        requestedAudio = streams.audio.matchingAudio(selected)
        current.value =
            NowPlaying(
                video = streams.video,
                streams = streams,
                duration = streams.video.durationMs,
                audio = requestedAudio,
                qualities = qualities,
                audioOnly = now.audioOnly,
                queue = now.queue.drop(index + 1),
                queueLoad = queueLoader.status,
            )
        remoteProgress()
        save()
        queueLoader.load()
    }

    internal fun returnToLocal(finished: Boolean) {
        val at = if (finished && now.duration > 0) now.duration else deps.casting.position
        current.update {
            it.copy(
                position = at,
                playing = false,
                wantsPlayback = false,
                phase = if (finished) Phase.Ended else Phase.Resolving,
            )
        }
        save()
        if (!finished) {
            budget.reset()
            // Disconnecting must never route the receiver's audio to the local speaker.
            resolve(cached = now.streams?.takeUnless { it.live })
        }
    }

    fun toggle() {
        if ((now.phase as? Phase.Failed)?.reason?.manualRetry == false) return
        if (cast.active) {
            if (deps.casting.playing.value) deps.casting.pause() else deps.casting.play()
            return
        }
        if (now.local != null && (now.phase == Phase.Ended || now.phase is Phase.Failed)) {
            startWhenReady = true
            if (now.phase == Phase.Ended) player.seekTo(0) else player.prepare()
            player.play()
            return
        }
        when (now.phase) {
            Phase.Ended -> {
                start(now.video ?: return, if (now.streams?.live == true) null else 0)
            }
            is Phase.Failed,
            Phase.WaitingForNetwork -> {
                budget.reset()
                startWhenReady = true
                current.update { it.copy(phase = Phase.Resolving) }
                resolve()
            }
            Phase.Resolving,
            is Phase.Recovering -> startWhenReady = !startWhenReady
            else -> if (player.playWhenReady) player.pause() else player.play()
        }
    }

    private fun readyPhase() = if (player.playWhenReady) Phase.Playing else Phase.Paused

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (visit == null || cast.active) return
        val phase =
            when (playbackState) {
                Player.STATE_BUFFERING -> Phase.Buffering
                Player.STATE_READY -> readyPhase()
                Player.STATE_ENDED -> Phase.Ended
                else -> return
            }
        current.update { it.copy(phase = phase) }
        if (playbackState == Player.STATE_READY && !player.isPlaying) {
            snapshot()
            if (now.streams?.live == true && progressJob?.isActive != true)
                progressJob = trackProgress()
        }
        if (phase == Phase.Ended) {
            preload.update(null)
            snapshot()
            save()
            advanceAfterEnd()
        }
    }

    private fun advanceAfterEnd() {
        if (!now.canAdvanceAfterEnd || !player.playWhenReady || cast.active) return
        // Let Media3 finish dispatching the previous item's callbacks before opening another.
        val ended = visit ?: return
        scope.launch {
            yield()
            if (visit === ended && now.canAdvanceAfterEnd && player.playWhenReady && !cast.active)
                next()
        }
    }

    private fun hasLocalVideo(): Boolean {
        val id = now.video?.id ?: return false
        return !cast.active && !videoDisabled && player.currentMediaItem?.mediaId == id
    }

    override fun onRenderedFirstFrame() {
        if (hasLocalVideo()) current.update { it.copy(renderedFrame = true) }
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (videoSize.width <= 0 || videoSize.height <= 0 || !hasLocalVideo()) return
        val ratio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
        if (ratio > 0f && ratio.isFinite()) current.update { it.copy(videoAspectRatio = ratio) }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (visit == null || cast.active) return
        val ready = player.playbackState == Player.STATE_READY
        progressJob?.cancel()
        if (isPlaying || ready && now.streams?.live == true) progressJob = trackProgress()
        current.update { it.withPlayback(isPlaying, if (ready) readyPhase() else it.phase) }
        if (now.started) {
            snapshot()
            save()
        }
        refreshPreload()
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK && !cast.active) {
            snapshot()
            save()
        }
    }

    override fun onTimelineChanged(timeline: Timeline, reason: Int) {
        if (now.streams?.live == true) snapshot()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (visit == null || cast.active) return
        startWhenReady = playWhenReady
        refreshPreload()
        // A running player will also send onIsPlayingChanged(false) for this pause.
        if (!playWhenReady && !now.playing) {
            snapshot()
            save()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        if (visit == null || cast.active || player.currentMediaItem?.mediaId != now.video?.id)
            return
        snapshot()
        if (now.local != null) {
            // A missing or corrupt local file must never trigger network recovery.
            current.update {
                it.copy(
                    phase = Phase.Failed(ErrorKind.Source),
                    playing = false,
                    wantsPlayback = false,
                )
            }
            return
        }
        val status =
            generateSequence<Throwable>(error) { it.cause }
                .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()
                ?.responseCode
        val cause =
            error.terminalMediaError()
                ?: when {
                    generateSequence<Throwable>(error) { it.cause }
                        .any { it is de.ytab.youtube.FormatChangedException } -> ErrorKind.Expired
                    status == 403 || status == 410 -> ErrorKind.Expired
                    error.errorCode in 4000..4999 -> ErrorKind.Decoder
                    error.errorCode in 2000..2999 -> ErrorKind.Network
                    else -> ErrorKind.Source
                }
        if (cause == ErrorKind.Decoder && !videoDisabled && now.picture != null)
            manualHeight = (now.picture!!.height - 1).coerceAtLeast(144)
        val streams = now.streams
        val windowExpired =
            streams?.live == true &&
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW
        if (
            preferLiveDash &&
                streams?.live == true &&
                streams.hls != null &&
                streams.dash != null &&
                cause.automaticRetry &&
                !windowExpired
        ) {
            preferLiveDash = false
            // Both URLs came from the same player response. A rejected DVR timeline or
            // initial DASH segment does not invalidate the separate live HLS playlist.
            if (now.reuseLivePlaylist(cause, error)) {
                current.update { it.copy(phase = Phase.Preparing, playing = false) }
                endpoint.replacing(now)
                resolve(cached = streams)
                return
            }
        }
        recover(cause, windowExpired)
    }

    private fun recover(kind: ErrorKind, windowExpired: Boolean = false) {
        preload.reset()
        val failure = budget.failure(kind, device.online)
        current.update {
            it.copy(
                phase = failure,
                playing = false,
                wantsPlayback = it.wantsPlayback && !failure.restricted,
            )
        }
        if (failure is Phase.Recovering) {
            // A long pause can outlive the current playlist. Try its live edge once before
            // resolving the whole title again. This counts against the same retry limit.
            if (windowExpired && failure.attempt == 1) {
                liveClock = LiveClock()
                player.seekToDefaultPosition()
                preparePlayer()
                return
            }
            val backoff =
                if (kind == ErrorKind.Expired && failure.attempt == 1) 1L
                else (500L shl (failure.attempt - 1)) + Random.nextLong(200)
            resolve(wait = backoff)
        }
    }

    internal fun networkRestored() {
        if (now.phase == Phase.WaitingForNetwork) {
            current.update { it.copy(phase = Phase.Resolving) }
            resolve()
        }
    }

    private fun snapshot() {
        if (cast.active || player.playbackState == Player.STATE_IDLE) return
        val item = player.currentMediaItem ?: return
        if (item.mediaId != now.video?.id) return
        if (now.streams?.live == true) {
            val timeline = player.currentTimeline
            val index = player.currentMediaItemIndex
            if (index !in 0 until timeline.windowCount) return
            val window = timeline.getWindow(index, liveWindow)
            val clock =
                liveClock.sample(
                    player.duration,
                    player.currentPosition,
                    player.bufferedPosition,
                    player.isCurrentMediaItemSeekable,
                    window.defaultPositionMs,
                    window.liveConfiguration?.targetOffsetMs ?: C.TIME_UNSET,
                    player.currentLiveOffset,
                    ready = player.playbackState == Player.STATE_READY,
                )
            current.update {
                it.copy(
                    duration = clock.duration,
                    position = clock.position,
                    buffered = clock.buffered,
                    dvr = clock.dvr,
                    liveOffsetMs = clock.offsetMs,
                    atLiveEdge = clock.atEdge,
                )
            }
            return
        }
        current.update {
            it.copy(
                position = player.currentPosition.coerceAtLeast(0),
                buffered = player.bufferedPosition.coerceAtLeast(0),
                duration = player.duration.takeIf { length -> length > 0 } ?: it.duration,
            )
        }
    }

    private fun save() {
        visit?.save(now, options.watchHistory)
    }

    private fun cancelWork() {
        holdSpeed(false)
        progressJob?.cancel()
        player.skipSilenceEnabled = false
        resolveJob?.cancel()
        preload.reset()
    }

    fun close() {
        trail.clear()
        queueLoader.reset()
        snapshot()
        cast.detach()
        save()
        visit = null
        cancelWork()
        player.stop()
        player.clearMediaItems()
        current.value = NowPlaying()
    }

    internal fun release() {
        close()
        player.removeListener(this)
        player.release()
    }
}
