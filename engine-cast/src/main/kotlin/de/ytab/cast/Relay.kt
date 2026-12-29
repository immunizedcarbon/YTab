@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package de.ytab.cast

import android.util.Base64
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import de.ytab.youtube.Streams
import de.ytab.youtube.Track
import io.github.biolend83.castwire.DashManifest
import io.github.biolend83.castwire.DashTrack
import java.io.*
import java.net.*
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** Shares only the selected representations. No arbitrary URL, hostname or filename input. */
internal class Relay(
    private val device: Receiver,
    private val streams: Streams,
    private val factory: DataSource.Factory,
    private val language: String?,
    private val relayClient: OkHttpClient,
) : Closeable {
    private val peer = device.address
    private val key =
        Base64.encodeToString(
            ByteArray(32).also(SecureRandom()::nextBytes),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING,
        )
    private val server = ServerSocket()
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val slots = Semaphore(6)
    private val media = mutableMapOf<String, Track>()
    private var manifest = ByteArray(0)
    private var live: HlsRelay? = null
    private val path = "/$key/main.mpd"
    lateinit var type: String
        private set

    fun start(protocol: Protocol): String {
        require(peer is Inet4Address && peer.isSiteLocalAddress)
        val local =
            DatagramSocket().use {
                requireNotNull(device.network).bindSocket(it)
                it.connect(peer, 8009)
                it.localAddress
            }
        require(local.isSiteLocalAddress)
        server.bind(InetSocketAddress(local, 0), 8)
        val base = "http://${local.hostAddress}:${server.localPort}"
        val combined = streams.muxed.firstOrNull { it.mimeType == "video/mp4" && it.length > 0 }
        val picture =
            streams.videoOnly
                .filter {
                    it.codecs.startsWith("avc1") &&
                        it.height in 1..1080 &&
                        it.width <= 1920 &&
                        it.indexRange != null &&
                        it.length > 0 &&
                        (protocol != Protocol.Cast ||
                            compatibleWithLegacyCast(
                                it.codecs,
                                it.width,
                                it.height,
                                it.fps.toDouble(),
                            ))
                }
                .maxWithOrNull(compareBy<Track> { it.height }.thenBy { it.fps })
        val sound =
            streams.audio
                .filter {
                    it.codecs.startsWith("mp4a") &&
                        it.indexRange != null &&
                        it.channels <= 2 &&
                        it.length > 0
                }
                .sortedByDescending { it.codecs == "mp4a.40.2" }
                .let { choices ->
                    choices.firstOrNull { language != null && it.language == language }
                        ?: choices.firstOrNull { it.original }
                        ?: choices.firstOrNull()
                }
        val url =
            if (streams.hls != null && picture == null) {
                type = HlsRelay.MIME
                val hls = HlsRelay(base, "/$key/live", relayClient, legacyCast = protocol == Protocol.Cast)
                live = hls
                hls.register(requireNotNull(streams.hls).toHttpUrl())
            } else if (
                combined != null && (protocol == Protocol.DLNA || picture == null || sound == null)
            ) {
                type = combined.mimeType
                media["/$key/combined.mp4"] = combined
                "$base/$key/combined.mp4"
            } else {
                val tracks =
                    listOf(requireNotNull(picture), requireNotNull(sound)).mapIndexed { i, t ->
                        val location = "/$key/$i.mp4"
                        media[location] = t
                        DashTrack(
                            base + location,
                            t.mimeType,
                            t.codecs,
                            t.bitrate,
                            requireNotNull(t.indexRange),
                            t.initRange,
                            t.width,
                            t.height,
                            t.fps,
                            language = t.language,
                            isDefaultAudio = true,
                        )
                    }
                manifest =
                    DashManifest.build(tracks, streams.video.durationMs / 1000.0).toByteArray()
                type = "application/dash+xml"
                base + path
            }
        scope.launch {
            while (isActive) {
                val client =
                    try {
                        server.accept()
                    } catch (_: IOException) {
                        break
                    }
                if (client.inetAddress != peer || !slots.tryAcquire()) {
                    client.close()
                    continue
                }
                connections.add(client)
                if (server.isClosed) {
                    client.close()
                    break
                }
                launch {
                    try {
                        client.use { serve(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Failed requests and aborted ranges must leave the accept loop alive.
                    } finally {
                        connections.remove(client)
                        slots.release()
                    }
                }
            }
        }
        return url
    }

    /** Refresh expiring SABR representations before the receiver sees a byte range or manifest. */
    fun checkTracks() {
        for (track in media.values) {
            if (!track.url.startsWith("sabr:")) continue
            val source = factory.createDataSource()
            try {
                source.open(
                    DataSpec.Builder()
                        .setUri(track.url)
                        .setKey(track.cacheKey)
                        .setLength(minOf(16_384L, track.length))
                        .build()
                )
                val first = ByteArray(16384)
                if (source.read(first, 0, first.size) <= 0) throw EOFException()
            } finally {
                source.close()
            }
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 5000
        val input = client.getInputStream().buffered()
        val request = StringBuilder()
        while (request.length < 8192 && !request.endsWith("\r\n\r\n")) {
            val b = input.read()
            if (b < 0) return
            request.append(b.toChar())
        }
        if (!request.endsWith("\r\n\r\n")) return
        val lines = request.toString().split("\r\n")
        val first = lines.first().split(' ')
        val method = first.first()
        if (method !in setOf("GET", "HEAD", "OPTIONS")) return
        val resource = first.getOrNull(1) ?: return
        val track = media[resource]
        val playlist = live?.takeIf { resource.startsWith("/$key/live/") }
        if (track == null && resource != path && playlist == null) return
        val output = client.getOutputStream().buffered()
        val common =
            "Cache-Control: no-store\r\n" +
                "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: Range\r\n" +
                "Access-Control-Expose-Headers: Content-Length, Content-Range\r\nAccess-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n" +
                "Accept-Ranges: bytes\r\nConnection: close\r\n"
        if (method == "OPTIONS") {
            output.write("HTTP/1.1 204 No Content\r\n$common\r\n".toByteArray())
            output.flush()
            return
        }
        val total = track?.length ?: manifest.size.toLong()
        val rangeHeaders = lines.filter { it.startsWith("range:", true) }
        val range =
            if (rangeHeaders.isEmpty()) null
            else
                rangeHeaders.singleOrNull()?.substringAfter(':')?.trim()?.let(RelayRange::parse)
                    ?: return output.rejectRange(common, total.takeIf { playlist == null })
        if (playlist != null) return playlist.serve(resource, method, range, common, output)
        output.serveBytes(method, common, range, total, track?.mimeType ?: type) { start, length ->
            if (track == null) output.write(manifest, start.toInt(), length.toInt())
            else {
                val source = factory.createDataSource()
                try {
                    source.open(
                        DataSpec.Builder()
                            .setUri(track.url)
                            .setKey(track.cacheKey)
                            .setPosition(start)
                            .setLength(length)
                            .build()
                    )
                    val buffer = ByteArray(65536)
                    while (!server.isClosed) {
                        val count = source.read(buffer, 0, buffer.size)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                } finally {
                    source.close()
                }
            }
        }
    }

    override fun close() {
        server.close()
        live?.close()
        scope.cancel()
        connections.forEach { releaseSafely { it.close() } }
        connections.clear()
    }
}

// First- and second-generation Chromecasts support H.264 High Level 4.1.
internal fun compatibleWithLegacyCast(
    codec: String,
    width: Int,
    height: Int,
    fps: Double,
): Boolean {
    val level = codec.takeLast(2).toIntOrNull(16) ?: return false
    return level <= 41 &&
        width <= 1920 &&
        height <= 1080 &&
        (fps <= 30 || (width <= 1280 && height <= 720 && fps <= 60))
}
