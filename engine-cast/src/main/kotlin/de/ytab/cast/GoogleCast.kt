package de.ytab.cast

import io.github.biolend83.castwire.CastSession
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private const val CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
private const val RECEIVER = "urn:x-cast:com.google.cast.receiver"
private const val MEDIA = "urn:x-cast:com.google.cast.media"
private const val DEVICE = "receiver-0"

private fun message(type: String, fields: JsonObjectBuilder.() -> Unit = {}) = buildJsonObject {
    put("type", type)
    fields()
}

private fun JsonObject.obj(key: String) = get(key) as? JsonObject

private fun JsonObject.value(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

internal data class ReceiverVolume(
    val level: Float? = null,
    val muted: Boolean? = null,
    val step: Float? = null,
) {
    companion object {
        fun read(volume: JsonObject?): ReceiverVolume {
            if (volume == null) return ReceiverVolume()
            val fixed = volume.value("controlType").equals("fixed", true)
            val canMute = volume.value("canMute")?.toBooleanStrictOrNull() ?: !fixed
            return ReceiverVolume(
                volume.value("level")?.toFloatOrNull()?.takeIf { !fixed && it in 0f..1f },
                volume.value("muted")?.toBooleanStrictOrNull()?.takeIf { canMute },
                volume.value("stepInterval")?.toFloatOrNull()?.takeIf {
                    !fixed && it > 0f && it <= 1f
                },
            )
        }
    }
}

/** Keep one Castwire channel and bind every media command to our acknowledged media session. */
internal class GoogleCast(
    private val link: CastLink,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
) : Remote {
    private class App(val transport: String, val session: String?) {
        fun matches(other: App?) =
            other != null &&
                transport == other.transport &&
                (session == null || other.session == null || session == other.session)
    }

    private class Loading(
        val request: Int,
        val url: String,
        val start: Long,
        val autoplay: Boolean,
    ) {
        val ready = CompletableDeferred<Boolean>()
        @Volatile var id: Int? = null
        var pauseSent = false
    }

    private class Status(
        val id: Int,
        val url: String,
        val state: String,
        val at: Long,
        val duration: Long,
        val rate: Double,
        val time: Long,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val receiverReady = CompletableDeferred<Unit>()
    @Volatile private var app: App? = null
    @Volatile private var status: Status? = null
    @Volatile private var pending: Loading? = null
    @Volatile private var lost = false
    @Volatile private var audio = ReceiverVolume()
    @Volatile private var lastReceiverStatus = 0L
    private var nextRequest = 70001
    private var previousId: Int? = null

    init {
        link.listen(::receive, ::stopped)
    }

    override val finished
        get() = !lost && status?.state == "FINISHED"

    val buffering
        get() = status?.state == "BUFFERING"

    override val canReplace
        get() = connected() && pending == null

    private fun stopped() {
        lost = true
        receiverReady.complete(Unit)
        pending?.ready?.complete(false)
    }

    @Synchronized
    private fun receive(namespace: String, source: String, body: JsonObject) {
        if (lost) return
        val type = body.value("type") ?: return
        when {
            namespace == RECEIVER && source == DEVICE && type == "RECEIVER_STATUS" ->
                body.obj("status")?.let(::receiverStatus)
            namespace == MEDIA && source == app?.transport -> {
                if (type == "MEDIA_STATUS") mediaStatus(body)
                else if (
                    type in setOf("LOAD_FAILED", "LOAD_CANCELLED", "INVALID_REQUEST", "ERROR") &&
                        body.value("requestId")?.toIntOrNull() == pending?.request &&
                        pending != null
                )
                    stopped()
            }
            namespace == CONNECTION && source == app?.transport && type == "CLOSE" -> stopped()
        }
    }

    private fun JsonObject.mediaReceiver(): App? {
        val apps = get("applications") as? JsonArray ?: return null
        val player =
            apps.filterIsInstance<JsonObject>().firstOrNull {
                it.value("appId") == CastSession.DEFAULT_MEDIA_RECEIVER
            } ?: return null
        val transport = player.value("transportId")?.takeIf { it.isNotBlank() } ?: return null
        return App(transport, player.value("sessionId"))
    }

    private fun receiverStatus(info: JsonObject) {
        info.obj("volume")?.let { audio = ReceiverVolume.read(it) }
        if (info["applications"] !is JsonArray) return
        val receiver = info.mediaReceiver()
        val bound = app
        if (bound != null && !bound.matches(receiver)) return stopped()
        if (receiver != null) {
            app = App(receiver.transport, receiver.session ?: bound?.session)
            lastReceiverStatus = clock()
            receiverReady.complete(Unit)
        }
    }

    // The request can resume before the listener processes the corresponding message.
    private fun ownsMedia(reply: JsonObject): Boolean {
        if (reply.value("type") != "MEDIA_STATUS") return false
        val items = reply["status"] as? JsonArray ?: return false
        if (items.isEmpty()) return finished
        val item = items.singleOrNull() as? JsonObject ?: return false
        val current = status ?: return false
        val url = item.obj("media")?.value("contentId")
        return item.value("mediaSessionId")?.toIntOrNull() == current.id &&
            (url.isNullOrBlank() || url == current.url)
    }

    private fun mediaStatus(body: JsonObject) {
        val item = (body["status"] as? JsonArray)?.firstOrNull() as? JsonObject
        val loading = pending
        val current = status
        if (item == null) {
            if (loading == null && current != null && !finished) stopped()
            return
        }
        val id = item.value("mediaSessionId")?.toIntOrNull() ?: return
        val media = item.obj("media")
        val url = media?.value("contentId")
        val state = item.value("playerState") ?: return
        val reason = item.value("idleReason")
        if (loading != null) {
            // The previous item can report FINISHED or INTERRUPTED after the new LOAD.
            if (id == current?.id) return
            if (loading.id == null) {
                if (body.value("requestId")?.toIntOrNull() != loading.request && url != loading.url)
                    return
                loading.id = id
            }
            if (id != loading.id || (!url.isNullOrBlank() && url != loading.url)) return stopped()
            if (state == "IDLE" && reason != null) return stopped()
            if (state != "PLAYING" && state != "PAUSED") return
            if (!loading.autoplay && state == "PLAYING") {
                if (!loading.pauseSent) {
                    loading.pauseSent = true
                    link.send(
                        MEDIA,
                        app?.transport ?: return,
                        message("PAUSE") { put("mediaSessionId", id) },
                    )
                }
                return
            }
        } else {
            if (current == null || id == previousId && state == "IDLE") return
            if (id != current.id || (!url.isNullOrBlank() && url != current.url)) return stopped()
            if (state == "IDLE" && reason != "FINISHED") {
                if (!finished) stopped()
                return
            }
        }
        val old = current?.takeIf { it.id == id }
        val duration = media?.milliseconds("duration") ?: old?.duration ?: 0L
        val ended = state == "IDLE" && reason == "FINISHED"
        val at =
            if (ended && duration > 0) duration
            else item.milliseconds("currentTime") ?: old?.at ?: loading?.start ?: 0L
        status =
            Status(
                id,
                loading?.url ?: old?.url.orEmpty(),
                if (ended) "FINISHED" else state,
                at,
                duration,
                item.value("playbackRate")?.toDoubleOrNull()?.takeIf { it in 0.0..8.0 }
                    ?: old?.rate
                    ?: 1.0,
                clock(),
            )
        if (loading != null) {
            previousId = current?.id
            pending = null
            loading.ready.complete(true)
        }
    }

    private fun JsonObject.milliseconds(name: String): Long? =
        value(name)
            ?.toDoubleOrNull()
            ?.takeIf { it.isFinite() && it >= 0.0 }
            ?.let { (it * 1000).toLong() }

    private suspend fun connect() {
        // Same receiver launch sequence as Castwire's CastSession.open.
        link.send(CONNECTION, DEVICE, message("CONNECT"), false)
        link.request(
            RECEIVER,
            DEVICE,
            message("LAUNCH") { put("appId", CastSession.DEFAULT_MEDIA_RECEIVER) },
            20_000,
        )
        // Castwire may resume a request before the listener has bound the receiver.
        if (app == null && withTimeoutOrNull(1500) { receiverReady.await() } == null) {
            withTimeout(8000) {
                val reply = link.request(RECEIVER, DEVICE, message("GET_STATUS"), 8000)
                if (reply.obj("status")?.mediaReceiver() != null) receiverReady.await()
            }
        }
        val target = app?.takeUnless { lost } ?: throw IOException("Receiver unavailable")
        link.send(CONNECTION, target.transport, message("CONNECT"), false)
        scope.launch {
            var tick = 0
            try {
                while (isActive && !lost) {
                    delay(1000)
                    if (lost) break
                    tick++
                    val loading = pending
                    val item = status
                    if (loading != null && tick % 2 == 0) {
                        // Some receivers acknowledge BUFFERING but omit the next unsolicited
                        // status. The normal session and content checks still guard the reply.
                        link.send(
                            MEDIA,
                            target.transport,
                            message("GET_STATUS") {
                                loading.id?.let { put("mediaSessionId", it) }
                            },
                        )
                    } else if (loading == null && item != null && !finished) {
                        link.send(
                            MEDIA,
                            target.transport,
                            message("GET_STATUS") { put("mediaSessionId", item.id) },
                        )
                    }
                    if (tick % 6 == 0) link.send(RECEIVER, DEVICE, message("GET_STATUS"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                stopped()
            }
        }
    }

    override suspend fun load(
        url: String,
        mime: String,
        title: String,
        at: Long,
        autoplay: Boolean,
        isLive: Boolean,
    ) {
        try {
            if (app == null) connect()
            else {
                // A fresh device and media status must still belong to this sender before
                // replacing.
                if (!canReplace) throw IOException("Cast session changed")
                val target = app ?: throw IOException("Missing media receiver")
                val device = link.request(RECEIVER, DEVICE, message("GET_STATUS"), 3500)
                if (
                    lost ||
                        device.value("type") != "RECEIVER_STATUS" ||
                        !target.matches(device.obj("status")?.mediaReceiver())
                ) {
                    stopped()
                    throw IOException("Cast receiver changed")
                }
                val reply = link.request(MEDIA, target.transport, message("GET_STATUS"), 3500)
                if (!ownsMedia(reply) || !canReplace) {
                    stopped()
                    throw IOException("Cast session changed")
                }
            }
            currentCoroutineContext().ensureActive()
            val loading =
                synchronized(this) {
                    if (lost) throw IOException("Cast connection closed")
                    val target = app ?: throw IOException("Missing media receiver")
                    val load = Loading(nextRequest++, url, at, autoplay)
                    pending = load
                    link.send(
                        MEDIA,
                        target.transport,
                        message("LOAD") {
                            put("requestId", load.request)
                            put("autoplay", autoplay)
                            // Omitting currentTime starts at the live edge. Zero seeks to the
                            // start.
                            if (!isLive) put("currentTime", at / 1000.0)
                            putJsonObject("media") {
                                put("contentId", url)
                                put("contentType", mime)
                                put("streamType", if (isLive) "LIVE" else "BUFFERED")
                                if (isLive) put("duration", -1)
                                putJsonObject("metadata") {
                                    put("metadataType", 0)
                                    put("title", title)
                                }
                            }
                        },
                        false,
                    )
                    load
                }
            if (withTimeoutOrNull(22_000) { loading.ready.await() } != true)
                throw IOException("Receiver did not start playback")
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("Receiver timed out")
        }
    }

    override fun playing(): Boolean? =
        when (status?.state) {
            "PLAYING" -> true
            "PAUSED",
            "FINISHED" -> false
            else -> null
        }

    private fun command(type: String, at: Long? = null) {
        val item = status ?: return
        val target = app ?: return
        if (!connected() || finished || pending != null) return
        link.send(
            MEDIA,
            target.transport,
            message(type) {
                put("mediaSessionId", item.id)
                if (at != null) put("currentTime", at / 1000.0)
            },
        )
    }

    override fun play() = command("PLAY")

    override fun pause() = command("PAUSE")

    override fun seek(position: Long) = command("SEEK", position)

    override fun level() = audio.level

    override fun muted() = audio.muted

    override fun step() = audio.step

    private suspend fun setDeviceVolume(value: JsonObject) {
        if (!connected() || finished) return
        try {
            // Some receivers acknowledge the command before applying the level. The controller
            // serializes controls. Let the hardware settle before publishing or writing again.
            val _ = withTimeoutOrNull(1000) {
                link.request(RECEIVER, DEVICE, message("SET_VOLUME") { put("volume", value) }, 1300)
            }
            delay(160)
            if (!connected() || finished) return
            val reply = link.request(RECEIVER, DEVICE, message("GET_STATUS"), 1300)
            if (reply.obj("status")?.obj("volume") == null)
                throw IOException("Missing volume confirmation")
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            throw IOException("Volume request timed out")
        }
    }

    override suspend fun volume(level: Float) =
        setDeviceVolume(buildJsonObject { put("level", level) })

    override suspend fun mute(value: Boolean) =
        setDeviceVolume(buildJsonObject { put("muted", value) })

    override fun position(): Long {
        val item = status ?: return 0L
        if (item.state != "PLAYING") return item.at
        val offset = ((clock() - item.time).coerceIn(0L, 15_000L) * item.rate).toLong()
        return item.at
            .coerceAtMost(Long.MAX_VALUE - offset)
            .plus(offset)
            .coerceAtMost(item.duration.takeIf { it > 0 } ?: Long.MAX_VALUE)
    }

    override fun connected(): Boolean {
        val item = status ?: return false
        return !lost && clock() - (if (finished) lastReceiverStatus else item.time) < 15_000
    }

    override fun release(stop: Boolean) {
        try {
            if (stop && !lost) {
                val started = pending?.id
                val destination = app?.transport
                if (started != null && destination != null)
                    link.send(
                        MEDIA,
                        destination,
                        message("STOP") { put("mediaSessionId", started) },
                    )
                else command("STOP")
            }
            app?.let { link.send(CONNECTION, it.transport, message("CLOSE"), false) }
            link.send(CONNECTION, DEVICE, message("CLOSE"), false)
        } finally {
            stopped()
            scope.cancel()
            link.close()
        }
    }
}
