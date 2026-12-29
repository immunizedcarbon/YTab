@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import androidx.media3.common.*
import com.google.common.util.concurrent.Futures
import de.ytab.core.Video

internal fun Video.sessionItem(): MediaItem =
    MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setArtist(channel).build())
        .build()

internal fun sessionCommands() =
    Player.Commands.Builder()
        .addAll(
            Player.COMMAND_RELEASE,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_STOP,
        )

// On failure ExoPlayer enters IDLE with the failed source still installed. Keep an existing
// session under Playback's control so Android Play cannot call prepare() on that source.
internal fun Phase.holdSession(replacing: Boolean): Boolean =
    when (this) {
        Phase.Resolving,
        Phase.Preparing -> replacing
        is Phase.Recovering,
        Phase.WaitingForNetwork,
        is Phase.Failed -> true
        else -> false
    }

internal enum class PendingCommand {
    Pause,
    PlayWhenReady,
    Retry,
}

internal fun Phase.pendingCommand(play: Boolean): PendingCommand? =
    when {
        !play -> PendingCommand.Pause
        this !is Phase.Failed -> PendingCommand.PlayWhenReady
        reason.manualRetry -> PendingCommand.Retry
        else -> null
    }

/**
 * The decoder owns one source at a time. Expose one additional window to MediaSession so that both
 * Android's skip action and Media3's hasNextMediaItem() describe the actual queue. Never resolve
 * streams or expose their addresses to construct the preview.
 */
internal class QueuePlayer(
    player: Player,
    private val advance: () -> Unit,
    private val setPendingPlay: (Boolean) -> Unit,
    private val stopPlayback: () -> Unit,
) : ForwardingSimpleBasePlayer(player) {
    private var next: Video? = null
    private var pending: NowPlaying? = null

    /**
     * Keep the session on the requested title while ExoPlayer releases the previous source. An
     * empty timeline would dismiss Android's media notification, even during a short skip.
     */
    fun replacing(target: NowPlaying) {
        if (pending == null && currentTimeline.isEmpty) return
        pending = target
        next = target.queue.firstOrNull()
        invalidateState()
    }

    fun update(now: NowPlaying) {
        val following = now.queue.firstOrNull()
        val held =
            now.takeIf {
                it.video != null &&
                    it.phase.holdSession(pending != null) &&
                    (pending != null || !currentTimeline.isEmpty)
            }
        if (next == following && pending == held) return
        pending = held
        next = following
        invalidateState()
    }

    private fun pendingState(now: NowPlaying): State {
        val video = checkNotNull(now.video)
        val loading = now.phase !is Phase.Failed
        val commands = sessionCommands()
        if (now.phase.pendingCommand(play = true) == null) commands.remove(Player.COMMAND_PLAY_PAUSE)
        val item =
            MediaItemData.Builder(video.id)
                .setMediaItem(video.sessionItem())
                .setDurationUs(if (now.duration > 0) now.duration * 1000 else C.TIME_UNSET)
                .build()
        return State.Builder()
            .setAvailableCommands(commands.build())
            .setPlaylist(listOf(item))
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(now.position)
            .setPlaybackState(if (loading) Player.STATE_BUFFERING else Player.STATE_IDLE)
            .setIsLoading(loading)
            .setPlayWhenReady(
                loading && now.wantsPlayback,
                Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST,
            )
            .build()
    }

    override fun getState(): State {
        val state = pending?.let(::pendingState) ?: super.getState()
        val commands =
            state.availableCommands
                .buildUpon()
                .remove(Player.COMMAND_CHANGE_MEDIA_ITEMS)
                .remove(Player.COMMAND_SET_MEDIA_ITEM)
        val result = state.buildUpon()
        val following = next
        if (following != null && !state.timeline.isEmpty) {
            val preview =
                MediaItemData.Builder("next/" + following.id)
                    .setMediaItem(following.sessionItem())
                    .build()
            result.setPlaylist(state.playlist + preview)
            commands.addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        }
        return result.setAvailableCommands(commands.build()).build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean) =
        if (pending == null) super.handleSetPlayWhenReady(playWhenReady)
        else Futures.immediateVoidFuture().also { setPendingPlay(playWhenReady) }

    override fun handleStop() = Futures.immediateVoidFuture().also { stopPlayback() }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) =
        if (mediaItemIndex == 1 && next != null) {
            advance()
            Futures.immediateVoidFuture()
        } else super.handleSeek(mediaItemIndex, positionMs, seekCommand)
}
