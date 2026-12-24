package de.ytab.cast

import android.net.Network
import java.io.IOException
import java.net.InetAddress
import java.net.URI

enum class Protocol {
    Cast,
    FCast,
    DLNA,
}

enum class QueueStart {
    Play,
    Pause,
    Keep,
}

data class Receiver(
    val name: String,
    val protocol: Protocol,
    val address: InetAddress,
    val port: Int,
    internal val transport: URI? = null,
    internal val controls: URI? = null,
    val model: String = "",
    val idle: Boolean? = null,
    internal val controlsDescription: URI? = null,
    internal val network: Network? = null,
) {
    override fun toString() = "Receiver(protocol=$protocol)"
}

/** Cleanup must continue even if an already vanished peer or service throws. */
internal inline fun releaseSafely(action: () -> Unit) {
    try {
        action()
    } catch (_: IOException) {
        /* closed socket */
    } catch (_: RuntimeException) {
        /* receiver or registration has already gone away */
    }
}

internal interface Remote {
    fun release(stop: Boolean)

    val finished: Boolean
        get() = false

    suspend fun load(
        url: String,
        mime: String,
        title: String,
        at: Long,
        autoplay: Boolean = true,
        isLive: Boolean = false,
    )

    fun play()

    fun pause()

    fun seek(position: Long)

    suspend fun volume(level: Float)

    suspend fun mute(value: Boolean) = Unit

    fun muted(): Boolean? = null

    fun step(): Float? = null

    val canReplace: Boolean
        get() = false

    fun position(): Long

    fun connected(): Boolean

    fun playing(): Boolean? = null

    fun level(): Float? = null
}

/** A pause may reach either the controller or the receiver first while the next title loads. */
internal fun Remote.autoplayForNext(start: QueueStart, playWhenReady: Boolean): Boolean =
    when (start) {
        QueueStart.Play -> true
        QueueStart.Pause -> false
        QueueStart.Keep -> finished || (playWhenReady && playing() != false)
    }

/** Protect the local history and Media3's microsecond timestamps from invalid device readings. */
internal fun receiverPosition(reported: Long, duration: Long, previous: Long): Long {
    val maxMs = Long.MAX_VALUE / 1000
    val limit = if (duration > 0) minOf(duration, maxMs) else maxMs
    // YouTube gives duration in whole seconds. A final fractional second is still valid.
    return if (reported in 0..(limit + 999)) reported.coerceAtMost(limit)
    else previous.coerceIn(0, limit)
}

internal suspend fun Remote.setLevel(value: Float) {
    val prior = level() ?: return
    if (!value.isFinite()) return
    val target = value.coerceIn(0f, 1f)
    volume(target)
    // Unmute only after the receiver confirms the new level. Never expose a stale high level.
    val confirmed = level() ?: return
    val tolerance = ((step() ?: 0f) / 2f).coerceIn(.011f, .025f)
    if (
        target > 0f &&
            muted() == true &&
            confirmed > 0f &&
            (target >= prior || confirmed < prior) &&
            kotlin.math.abs(confirmed - target) <= tolerance
    )
        mute(false)
}
