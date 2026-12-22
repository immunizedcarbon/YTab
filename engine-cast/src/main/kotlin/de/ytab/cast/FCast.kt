package de.ytab.cast

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import kotlinx.coroutines.*
import org.json.JSONObject

internal class FCast(device: Receiver) : Remote {
    private val socket =
        requireNotNull(device.network).socketFactory.createSocket().apply {
            try {
                connect(InetSocketAddress(device.address, device.port), 4000)
            } catch (e: Exception) {
                releaseSafely { close() }
                throw e
            }
        }
    private val output = DataOutputStream(socket.getOutputStream())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ready = CompletableDeferred<Boolean>()
    @Volatile private var positionMs = 0L
    @Volatile private var reportedLevel: Float? = null
    @Volatile private var active: Boolean? = null
    @Volatile private var lastPacket = 0L
    @Volatile private var lastReport = 0L
    @Volatile private var speed = 1.0
    @Volatile private var duration = Long.MAX_VALUE

    @Synchronized
    private fun send(op: Int, json: JSONObject? = null) {
        val body = json?.toString()?.toByteArray() ?: ByteArray(0)
        require(body.size < 32000)
        output.writeInt(Integer.reverseBytes(body.size + 1))
        output.writeByte(op)
        output.write(body)
        output.flush()
    }

    override suspend fun load(
        url: String,
        mime: String,
        title: String,
        at: Long,
        autoplay: Boolean,
        isLive: Boolean,
    ) {
        positionMs = at
        scope.launch {
            try {
                val input = DataInputStream(socket.getInputStream())
                while (isActive) {
                    val size = Integer.reverseBytes(input.readInt())
                    require(size in 1..32000)
                    val op = input.readUnsignedByte()
                    val data = ByteArray(size - 1).also { input.readFully(it) }
                    lastPacket = System.nanoTime()
                    when (op) {
                        6 -> {
                            val update = JSONObject(data.decodeToString())
                            val state = update.optInt("state")
                            if (state !in 1..2) {
                                if (ready.isCompleted) break
                                continue
                            }
                            positionMs =
                                (update.optDouble("time", 0.0) * 1000).toLong().coerceAtLeast(0L)
                            duration =
                                (update.optDouble("duration", 0.0) * 1000).toLong().takeIf {
                                    it > 0
                                } ?: Long.MAX_VALUE
                            speed = update.optDouble("speed", 1.0).takeIf { it in 0.0..8.0 } ?: 1.0
                            active = state == 1
                            lastReport = System.nanoTime()
                            if (!autoplay && state == 1 && !ready.isCompleted) {
                                pause()
                                continue
                            }
                            ready.complete(true)
                        }
                        7 -> {
                            reportedLevel =
                                JSONObject(data.decodeToString())
                                    .optDouble("volume")
                                    .toFloat()
                                    .takeIf { it in 0f..1f }
                        }
                        9 -> break
                        12 -> send(13)
                        // Some newer receivers also announce replacement content to v2 senders.
                        15 ->
                            if (
                                JSONObject(data.decodeToString())
                                    .optJSONObject("playData")
                                    ?.optString("url") != url
                            )
                                break
                    }
                }
            } catch (_: Exception) {
                /* Socket closed. */
            } finally {
                ready.complete(false)
                socket.close()
            }
        }
        send(11, JSONObject().put("version", 2))
        send(1, JSONObject().put("container", mime).put("url", url).put("time", at / 1000.0))
        if (withTimeoutOrNull(12000) { ready.await() } != true)
            throw IOException("FCast did not start playback")
        // Playback updates may be sent only on state changes. Use protocol pings for liveness.
        scope.launch {
            while (isActive && !socket.isClosed) {
                delay(10_000)
                try {
                    send(12)
                } catch (_: IOException) {
                    socket.close()
                }
            }
        }
    }

    override fun pause() = send(2)

    override fun play() = send(3)

    override fun seek(position: Long) = send(5, JSONObject().put("time", position / 1000.0))

    override suspend fun volume(level: Float) =
        send(8, JSONObject().put("volume", level.toDouble()))

    override fun level() = reportedLevel

    override fun playing() = active

    override fun position(): Long {
        val offset =
            if (active == true)
                (((System.nanoTime() - lastReport).coerceAtLeast(0L) / 1_000_000) * speed).toLong()
            else 0L
        return (positionMs.coerceAtMost(Long.MAX_VALUE - offset) + offset).coerceAtMost(duration)
    }

    override fun connected() =
        !socket.isClosed && (System.nanoTime() - lastPacket < 30_000_000_000L)

    override fun release(stop: Boolean) {
        if (stop && ready.isCompleted) releaseSafely { send(4) }
        socket.close()
        scope.cancel()
    }
}
