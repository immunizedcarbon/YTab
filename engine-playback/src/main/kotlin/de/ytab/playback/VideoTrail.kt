package de.ytab.playback

import de.ytab.core.Video

/** Session-only navigation. Never retain a NowPlaying, a resolved stream or a local URI here. */
internal class VideoTrail {
    private sealed interface Step

    private class Played(val video: Video, val skipped: List<Video>) : Step {
        // Carry forward edits and newly loaded pages. Skipped items were never played.
        fun restore(current: NowPlaying, cursor: QueueLoader.Cursor?, autoplay: Boolean) =
            Target(
                video,
                buildList {
                    addAll(skipped)
                    add(requireNotNull(current.video))
                    addAll(current.queue)
                },
                cursor,
                autoplay,
            )
    }

    private class Opened(val target: Target) : Step

    class Target(
        val video: Video,
        val queue: List<Video>,
        val cursor: QueueLoader.Cursor?,
        val autoplay: Boolean,
    )

    private val steps = ArrayDeque<Step>()

    val hasPrevious
        get() = steps.isNotEmpty()

    private fun push(step: Step) {
        if (steps.size == 32) steps.removeFirst()
        steps.addLast(step)
    }

    fun open(current: NowPlaying, next: Video, cursor: QueueLoader.Cursor?) {
        val video = current.video ?: return
        val last = steps.lastOrNull()
        if (video.id != next.id) {
            push(Opened(Target(video, current.queue, cursor, autoplay = false)))
        } else if (last is Played) {
            // The same video can start another queue. Freeze the old tail without repeating it.
            steps[steps.lastIndex] = Opened(last.restore(current, cursor, autoplay = false))
        }
    }

    fun advance(current: NowPlaying, index: Int) {
        val video = current.video ?: return
        push(Played(video, current.queue.take(index)))
    }

    fun previous(current: NowPlaying, cursor: QueueLoader.Cursor?): Target? {
        if (current.video == null) return null
        return when (val step = steps.removeLastOrNull()) {
            is Opened -> step.target
            is Played -> step.restore(current, cursor, current.wantsPlayback)
            null -> null
        }
    }

    fun clear() = steps.clear()
}
