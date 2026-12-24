@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.playback

import android.os.Looper
import androidx.media3.common.*
import com.google.common.util.concurrent.Futures
import de.ytab.cast.CastController
import de.ytab.cast.QueueStart
import kotlin.math.roundToInt

internal const val REMOTE_VOLUME_STEP = .05f

/** A remote Media3 endpoint, so system media and volume commands follow the actual output. */
internal class RemotePlayer(private val playback: Playback, private val cast: CastController) :
    SimpleBasePlayer(Looper.getMainLooper()) {
    fun refresh() = invalidateState()

    override fun getState(): State {
        val now = playback.state.value
        val video = now.video ?: return State.Builder().build()
        val level = cast.volumeLevel.value
        val controls = sessionCommands()
        if (level != null)
            controls.addAll(
                Player.COMMAND_GET_DEVICE_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
            )
        val seekable = now.duration > 0 && now.streams?.live != true
        if (seekable)
            controls.addAll(
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_BACK,
                Player.COMMAND_SEEK_FORWARD,
            )
        val next = now.queue.firstOrNull()?.takeIf { cast.canReplace }
        if (next != null)
            controls.addAll(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
        val data =
            MediaItemData.Builder(video.id)
                .setMediaItem(video.sessionItem())
                .setDurationUs(if (seekable) now.duration * 1000 else C.TIME_UNSET)
                .setIsSeekable(seekable)
                .build()
        val timeline = buildList {
            add(data)
            if (next != null) {
                add(
                    MediaItemData.Builder("next/" + next.id)
                        .setMediaItem(next.sessionItem())
                        .build()
                )
            }
        }
        return State.Builder()
            .setAvailableCommands(controls.build())
            .setDeviceInfo(
                DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
                    .setMaxVolume(if (level == null) 0 else 100)
                    .build()
            )
            .setDeviceVolume(((level ?: 0f) * 100).roundToInt())
            .setIsDeviceMuted(cast.muted.value == true)
            .setPlaylist(timeline)
            .setCurrentMediaItemIndex(0)
            .setContentPositionMs(cast.position)
            .setPlaybackState(Player.STATE_READY)
            .setPlayWhenReady(cast.playing.value, Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE)
            .build()
    }

    private inline fun command(action: () -> Unit) =
        Futures.immediateVoidFuture().also {
            if (playback.cast.active) action()
        }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean) = command {
        if (playWhenReady) cast.play() else cast.pause()
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int) = command {
        cast.volume(deviceVolume / 100f)
    }

    override fun handleIncreaseDeviceVolume(flags: Int) = command { cast.adjustVolume(REMOTE_VOLUME_STEP) }

    override fun handleDecreaseDeviceVolume(flags: Int) = command { cast.adjustVolume(-REMOTE_VOLUME_STEP) }

    override fun handleSetDeviceMuted(muted: Boolean, flags: Int) = command { cast.mute(muted) }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int) = command {
        if (mediaItemIndex == 1 || seekCommand == Player.COMMAND_SEEK_TO_NEXT)
            playback.cast.next(0, QueueStart.Keep)
        else playback.seek(positionMs)
    }

    override fun handleStop() = command { playback.close() }

    override fun handleRelease() = Futures.immediateVoidFuture()
}
