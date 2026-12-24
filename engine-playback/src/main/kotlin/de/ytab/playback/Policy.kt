package de.ytab.playback

import de.ytab.youtube.AccessReason
import kotlin.math.ln

@JvmInline value class BitrateBps(val value: Int)

class Throughput(private val low: Double = .75, private val high: Double = 1.35) {
    var constrained = false
        private set

    private var estimate = 0.0
    private var error = 1.0

    /** Scalar Kalman update on throughput relative to the selected representation. */
    fun sample(measured: Long, required: BitrateBps): Double {
        val measurement = measured.coerceAtLeast(0).toDouble() / required.value.coerceAtLeast(1)
        if (estimate == 0.0) estimate = measurement
        error += .16
        val gain = error / (error + .25)
        estimate += gain * (measurement - estimate)
        error *= 1 - gain
        if (estimate < low) constrained = true
        if (estimate > high) constrained = false
        return estimate
    }
}

object Bola {
    /** BOLA-BASIC utility with bitrates as equal-duration segment size estimates. */
    fun select(
        ladder: List<Int>,
        bufferSeconds: Double,
        targetSeconds: Double,
        ceiling: Long,
    ): Int {
        require(ladder.isNotEmpty() && ladder.all { it > 0 } && targetSeconds > 0)
        val floor = ladder.min()
        val gain = targetSeconds / (ln(ladder.max().toDouble() / floor) + 1.0)
        return ladder
            .filter { it <= ceiling || it == floor }
            .maxBy {
                (gain * (ln(it.toDouble() / floor) + 1.0) - bufferSeconds) / it
            }
    }
}

/** Byte-weighted S3-FIFO. Ghost keys retain no payload and are bounded by byte weight. */
class S3Fifo<K : Any>(private val capacity: Long) {
    private data class Item(val bytes: Long, var hits: Int = 0)

    private val small = LinkedHashMap<K, Item>()
    private val main = LinkedHashMap<K, Item>()
    private val ghost = LinkedHashMap<K, Long>()
    private var smallBytes = 0L
    private var ghostBytes = 0L
    var size = 0L
        private set

    init {
        require(capacity > 0)
    }

    fun touch(key: K) {
        val item = small[key] ?: main[key] ?: return
        item.hits = minOf(3, item.hits + 1)
    }

    fun remove(key: K) {
        val item = small.remove(key)?.also { smallBytes -= it.bytes } ?: main.remove(key) ?: return
        size -= item.bytes
    }

    fun add(key: K, bytes: Long): List<K> {
        require(bytes > 0)
        remove(key)
        val seen = ghost.remove(key)
        if (seen != null) {
            ghostBytes -= seen
            main[key] = Item(bytes)
        } else {
            small[key] = Item(bytes)
            smallBytes += bytes
        }
        size += bytes
        return trim()
    }

    fun trim(incoming: Long = 0): List<K> = buildList {
        while (this@S3Fifo.size > 0 && this@S3Fifo.size + incoming > capacity) {
            if (smallBytes > capacity / 10 || main.isEmpty()) {
                val key = small.keys.first()
                val item = small.remove(key)!!
                smallBytes -= item.bytes
                if (item.hits > 1) {
                    main[key] = item.apply { hits = 0 }
                    continue
                }
                ghost[key] = item.bytes
                ghostBytes += item.bytes
                while (ghostBytes > capacity * 9 / 10) ghostBytes -=
                    ghost.remove(ghost.keys.first())!!
                this@S3Fifo.size -= item.bytes
                add(key)
            } else {
                val key = main.keys.first()
                val item = main.remove(key)!!
                if (item.hits > 0) {
                    item.hits--
                    main[key] = item
                } else {
                    this@S3Fifo.size -= item.bytes
                    add(key)
                }
            }
        }
    }
}

sealed interface ErrorKind {
    data object RateLimit : ErrorKind

    data object Unavailable : ErrorKind

    data class Restricted(val access: AccessReason) : ErrorKind

    data object Expired : ErrorKind

    data object Network : ErrorKind

    data object Decoder : ErrorKind

    data object Source : ErrorKind

    val restricted
        get() = this is Restricted || this == Unavailable

    val automaticRetry
        get() = !restricted && this != RateLimit

    val manualRetry
        get() =
            when (this) {
                Unavailable -> false
                is Restricted ->
                    access == AccessReason.LiveOffline ||
                        access == AccessReason.Upcoming ||
                        access == AccessReason.NotPlayable
                else -> true
            }
}

sealed interface Phase {
    val restricted
        get() = this is Failed && reason.restricted

    val allowsSeeking: Boolean
        get() =
            when (this) {
                Preparing,
                Buffering,
                Playing,
                Paused,
                Seeking,
                Ended -> true
                Idle,
                Resolving,
                is Recovering,
                WaitingForNetwork,
                is Failed -> false
            }

    data object Idle : Phase

    data object Resolving : Phase

    data object Preparing : Phase

    data object Buffering : Phase

    data object Playing : Phase

    data object Paused : Phase

    data object Seeking : Phase

    data class Recovering(val reason: ErrorKind, val attempt: Int) : Phase

    data object WaitingForNetwork : Phase

    data object Ended : Phase

    data class Failed(val reason: ErrorKind) : Phase
}

class Recovery(private val maxAttempts: Int = 3) {
    var attempts = 0
        private set

    fun reset() {
        attempts = 0
    }

    // The progress loop restarts on every interruption. A long broadcast may encounter
    // unrelated outages, whereas a single bad stream must still exhaust its retries.
    internal fun onProgress(live: Boolean, consecutiveSeconds: Int) {
        if (live && consecutiveSeconds == 60) reset()
    }

    fun failure(kind: ErrorKind, online: Boolean): Phase =
        when {
            !kind.automaticRetry -> Phase.Failed(kind)
            !online -> Phase.WaitingForNetwork
            attempts >= maxAttempts -> Phase.Failed(kind)
            else -> Phase.Recovering(kind, ++attempts)
        }
}
