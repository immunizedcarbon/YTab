@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.cast

import android.content.Context
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.media3.datasource.DataSource
import de.ytab.youtube.FormatChangedException
import de.ytab.youtube.Streams
import de.ytab.youtube.YoutubeHttp
import io.github.biolend83.castwire.*
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

class CastController(
    private val app: Context,
    private val source: DataSource.Factory,
    private val relayClient: OkHttpClient,
) : Closeable {
    private val connectivity = app.getSystemService(ConnectivityManager::class.java)
    private val wire = Castwire(CastwireConfig(httpClient = YoutubeHttp.client))
    private var relay: Relay? = null
    @Volatile private var remote: Remote? = null
    @Volatile private var generation = 0L
    @Volatile private var loading: Pair<Remote, Job>? = null
    @Volatile private var stopping: Remote? = null
    @Volatile
    var finished = false
        private set

    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitor: Job? = null
    private val target = MutableStateFlow<Receiver?>(null)
    val receiver = target.asStateFlow()
    private val progress = MutableStateFlow(0L)
    private var duration = 0L
    val positionMs = progress.asStateFlow()
    val position
        get() = progress.value

    private val active = MutableStateFlow(false)
    val playing = active.asStateFlow()
    private val level = MutableStateFlow<Float?>(null)
    val volumeLevel = level.asStateFlow()

    private val muteState = MutableStateFlow<Boolean?>(null)
    val muted = muteState.asStateFlow()
    private val waiting = MutableStateFlow(false)
    val awaitingNext = waiting.asStateFlow()
    private val wake = RelayWake(app)
    @Volatile private var keepNext = false
    val canReplace
        get() = remote?.canReplace == true

    fun keepForNext(value: Boolean) {
        keepNext = value
    }

    suspend fun discover(
        castOnly: Boolean = false,
        onFound: (Receiver) -> Unit = {},
    ): List<Receiver> = findReceivers(app, wire, castOnly, onFound)

    private fun checkNetwork(device: Receiver) {
        if (device.network == null || device.network != connectivity.activeNetwork)
            throw IOException("Receiver network changed")
    }

    suspend fun connect(
        device: Receiver,
        streams: Streams,
        language: String?,
        at: Long,
        autoplay: Boolean = true,
    ) =
        withContext(Dispatchers.IO) {
            lock.withLock {
                require(device.address.isSiteLocalAddress && device.port in 1..65535)
                checkNetwork(device)
                disconnectLocked(requested = true)
                finished = false
                val server = Relay(device, streams, source, language, relayClient)
                relay = server
                try {
                    val url = server.start(device.protocol)
                    server.checkTracks()
                    ensureActive()
                    checkNetwork(device)
                    val client =
                        when (device.protocol) {
                            Protocol.Cast -> GoogleCast(CastwireLink(device))
                            Protocol.FCast -> FCast(device)
                            Protocol.DLNA -> Dlna(device)
                        }
                    remote = client
                    checkNetwork(device)
                    load(client, url, server.type, streams, at, autoplay)
                    ensureActive()
                    checkNetwork(device)
                    startTracking(client, streams, at, autoplay)
                    target.value = device
                } catch (e: Exception) {
                    disconnectLocked(requested = e is CancellationException)
                    throw e
                }
            }
        }

    /**
     * Prepare the next relay while the old one is available. Replace only on the same connection.
     */
    suspend fun replace(
        streams: Streams,
        language: String?,
        at: Long = 0,
        start: QueueStart = QueueStart.Play,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val client = remote?.takeIf { it.canReplace } ?: return@withContext false
            val originalGeneration = generation
            val device = target.value ?: return@withContext false
            val server = Relay(device, streams, source, language, relayClient)
            try {
                checkNetwork(device)
                val url = server.start(device.protocol)
                server.checkTracks()
                ensureActive()
                lock.withLock {
                    if (
                        remote !== client ||
                            stopping === client ||
                            originalGeneration != generation ||
                            !client.canReplace
                    )
                        return@withLock false
                    monitor?.cancel()
                    try {
                        checkNetwork(device)
                        val autoplay = client.autoplayForNext(start, active.value)
                        load(client, url, server.type, streams, at, autoplay)
                        ensureActive()
                        startTracking(client, streams, at, autoplay)
                        val old = relay
                        relay = server
                        releaseSafely { old?.close() }
                        true
                    } catch (e: Exception) {
                        disconnectLocked(requested = e is CancellationException)
                        throw e
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: FormatChangedException) {
                throw e
            } catch (_: Exception) {
                false
            } finally {
                if (relay !== server) releaseSafely { server.close() }
            }
        }

    private suspend fun load(
        client: Remote,
        url: String,
        mime: String,
        streams: Streams,
        at: Long,
        autoplay: Boolean,
    ) = coroutineScope {
        loading = client to coroutineContext.job
        try {
            client.load(url, mime, streams.video.title, at, autoplay, streams.live)
        } finally {
            loading = null
        }
    }

    private fun startTracking(
        client: Remote,
        streams: Streams,
        at: Long,
        autoplay: Boolean,
    ) {
        val position = client.position().takeIf { it > 0 } ?: at
        if (!client.connected()) throw IOException("Receiver lost during handoff")
        generation++
        finished = false
        duration = if (streams.live) 0L else streams.video.durationMs
        progress.value = receiverPosition(position, duration, at)
        active.value = client.playing() ?: autoplay
        wake.update(client.wakeAction)
        updateVolume(client)
        waiting.value = false
        monitor = scope.launch { follow(client) }
    }

    private fun updateVolume(client: Remote) {
        level.value = client.level()?.takeIf { it in 0f..1f }
        muteState.value = client.muted()
    }

    private suspend fun follow(client: Remote) {
        var deadline = 0L
        while (currentCoroutineContext().isActive) {
            delay(1000)
            try {
                if (!client.connected()) break
                checkNetwork(target.value ?: break)
                // DLNA's status request can block. Publish only to the same live session.
                val position = client.position()
                lock.withLock {
                    if (remote !== client) return
                    if (!client.connected()) {
                        disconnectLocked()
                        return
                    }
                    progress.value = receiverPosition(position, duration, progress.value)
                    client.playing()?.let { active.value = it }
                    updateVolume(client)
                    wake.update(client.wakeAction)
                    if (client.finished) {
                        val now = SystemClock.elapsedRealtime()
                        if (deadline == 0L) deadline = now + 25_000
                        if (!keepNext || !client.canReplace || now >= deadline) {
                            disconnectLocked()
                            return
                        }
                        waiting.value = true
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                break
            }
        }
        lock.withLock { if (remote === client) disconnectLocked() }
    }

    private fun send(block: suspend Remote.() -> Unit) {
        val client = remote ?: return
        val originalGeneration = generation
        scope.launch {
            lock.withLock {
                if (remote !== client || stopping === client || originalGeneration != generation)
                    return@withLock
                try {
                    when {
                        !client.connected() -> disconnectLocked()
                        !client.finished -> client.block()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    disconnectLocked()
                }
            }
        }
    }

    fun play() = send {
        play()
        active.value = true
    }

    fun pause() = send {
        pause()
        active.value = false
        wake.update(RelayWakeAction.Release)
    }

    fun seek(at: Long) = send { seek(at.coerceAtLeast(0)) }

    fun volume(level: Float) = changeSound { setLevel(level) }

    fun adjustVolume(delta: Float) = changeSound {
        val current = level() ?: return@changeSound
        if (delta.isFinite() && delta != 0f) {
            val distance = maxOf(kotlin.math.abs(delta), step() ?: 0f)
            setLevel(current + if (delta > 0) distance else -distance)
        }
    }

    fun mute(value: Boolean) = changeSound { if (muted() != null) mute(value) }

    private fun changeSound(block: suspend Remote.() -> Unit) = send {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Unsupported device controls must not end media playback.
        }
        updateVolume(this)
    }

    fun disconnect() {
        val client = remote ?: return
        stopping = client
        loading?.takeIf { it.first === client }?.second?.cancel()
        scope.launch { lock.withLock { if (remote === client) disconnectLocked(requested = true) } }
    }

    private fun disconnectLocked(requested: Boolean = false) {
        monitor?.cancel()
        monitor = null
        wake.update(RelayWakeAction.Release)
        val client = remote
        remote = null
        stopping = null
        if (client != null) {
            val stop = requested && client.connected()
            finished = client.finished || waiting.value
            if (client is GoogleCast && (finished || stop)) {
                val last = client.position().takeIf { it > 0 } ?: progress.value
                progress.value = receiverPosition(last, duration, progress.value)
            }
            releaseSafely {
                client.release(requested && (client is GoogleCast || stop && !finished))
            }
        }
        releaseSafely { relay?.close() }
        relay = null
        level.value = null
        muteState.value = null
        waiting.value = false
        // Publish the final position and paused state before the receiver disappears.
        active.value = false
        target.value = null
    }

    override fun close() {
        loading?.second?.cancel()
        scope.launch {
            lock.withLock {
                disconnectLocked(requested = true)
                wire.close()
            }
            scope.cancel()
        }
    }
}
