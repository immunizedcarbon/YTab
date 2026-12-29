package de.ytab.cast

import java.io.Closeable
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8

private enum class RelayResource { Playlist, Segment }

private fun HttpUrl.allowedMediaOrigin() =
    isHttps && port == 443 && username.isEmpty() && password.isEmpty() &&
        (host.endsWith(".googlevideo.com") || host.endsWith(".youtube.com") || host == "youtube.com")

/** A receiver can address only URLs previously supplied in a verified YouTube playlist. */
internal class HlsRelay(
    private val base: String,
    private val prefix: String,
    private val client: OkHttpClient,
    private val legacyCast: Boolean = false,
) : Closeable {
    private val paths = LinkedHashMap<String, HttpUrl>(64, 0.75f, true)
    private val next = AtomicLong()
    private val active = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false

    init {
        require(!client.followRedirects)
    }

    @Synchronized
    fun register(url: HttpUrl, playlist: Boolean = true): String {
        require(url.allowedMediaOrigin())
        val ext =
            when {
                playlist || url.encodedPath.endsWith(".m3u8", true) -> ".m3u8"
                url.encodedPath.endsWith(".ts", true) -> ".ts"
                else -> ""
            }
        val key =
            paths.entries.firstOrNull { it.value == url && it.key.endsWith(ext) }?.key
                ?: "$prefix/${next.incrementAndGet()}$ext"
        paths[key] = url
        if (paths.size > 2048) {
            // A live playlist retains the same URL while thousands of segments rotate through it.
            val expired =
                paths.keys.firstOrNull { !it.endsWith(".m3u8") && it != key } ?: paths.keys.first()
            paths.remove(expired)
        }
        return base + key
    }

    private fun playlistLines(text: String): Sequence<String> {
        val lines = text.lineSequence()
        if (!legacyCast || STREAM !in text) return lines
        val supported = lines.filter { it.startsWith(STREAM) && compatibleVariant(it) }.toSet()
        // Leave the choice to the receiver if no variant advertises a compatible format.
        if (supported.isEmpty()) return lines
        var skipUri = false
        return lines.filter { line ->
            when {
                line.startsWith(STREAM) -> {
                    skipUri = line !in supported
                    !skipUri
                }
                skipUri && line.isNotBlank() && !line.startsWith('#') -> {
                    skipUri = false
                    false
                }
                else -> true
            }
        }
    }

    internal fun rewrite(text: String, origin: HttpUrl): ByteArray {
        require(text.startsWith("#EXTM3U"))
        fun link(raw: String, playlist: Boolean) =
            register(requireNotNull(origin.resolve(raw)), playlist)
        var variant = false
        return playlistLines(text)
            // Comments, session metadata and segment titles are unnecessary for playback.
            .filterNot {
                it.startsWith("#") &&
                    (!it.startsWith("#EXT") || it.startsWith("#EXT-X-SESSION-DATA:"))
            }
            .joinToString("\n") { line ->
                when {
                    line.isBlank() -> ""
                    line.startsWith("#EXTINF:") -> line.substringBefore(',') + ","
                    line.startsWith("#EXT") -> {
                        val tag = line.substringBefore(':')
                        if (tag == "#EXT-X-STREAM-INF") variant = true
                        uriField.replace(line) { m ->
                            "URI=\"${link(m.groupValues[1], tag in playlistTags)}\""
                        }
                    }
                    else -> link(line.trim(), variant).also { variant = false }
                }
            }
            .toByteArray()
    }

    fun serve(path: String, method: String, range: RelayRange?, common: String, out: OutputStream) {
        val target = synchronized(this) { paths[path] } ?: return
        val resource = if (path.endsWith(".m3u8")) RelayResource.Playlist else RelayResource.Segment
        val request =
            Request.Builder()
                .url(target)
                .apply {
                    // A receiver's offsets refer to the rewritten playlist, never the original.
                    if (resource == RelayResource.Segment && range != null) header("Range", range.header)
                }
                .build()
        fetch(request) { reply -> forward(reply, resource, method, range, common, out) }
    }

    // CDN redirects are common on live segments. Validate each hop before making a request,
    // close the previous response first and keep the final call cancellable while streaming.
    private inline fun fetch(initial: Request, deliver: (Response) -> Unit) {
        var request = initial
        for (hop in 0..MAX_REDIRECTS) {
            val call = client.newCall(request)
            active.add(call)
            try {
                if (closed) return
                call.execute().use { reply ->
                    if (reply.isSuccessful) return deliver(reply)
                    if (!reply.isRedirect || hop == MAX_REDIRECTS) throw IOException("HLS ${reply.code}")
                    val next = reply.header("Location")?.let(request.url::resolve)
                    if (next == null || !next.allowedMediaOrigin() || next == request.url)
                        throw IOException("Invalid HLS redirect")
                    request = request.newBuilder().url(next).build()
                }
            } finally {
                active.remove(call)
            }
        }
    }

    private fun forward(
        reply: Response,
        resource: RelayResource,
        method: String,
        range: RelayRange?,
        common: String,
        out: OutputStream,
    ) {
        val body = reply.body
        val type = body.contentType()?.toString().orEmpty()
        if (
            resource == RelayResource.Playlist ||
                type.contains("mpegurl", true) ||
                body.source().rangeEquals(0, playlistStart)
        ) {
            if (reply.code != 200 || body.source().request(2_097_153))
                throw IOException("Invalid HLS playlist response")
            val bytes = rewrite(body.string(), reply.request.url)
            return out.serveBytes(method, common, range, bytes.size.toLong(), MIME) {
                start,
                length ->
                out.write(bytes, start.toInt(), length.toInt())
            }
        }
        val length = body.contentLength()
        val segmentType = segmentMime(type, body.source())
        val header = buildString {
            append("HTTP/1.1 ")
                .append(if (reply.code == 206) "206 Partial Content" else "200 OK")
                .append("\r\n")
            append(common)
            append("Content-Type: ").append(segmentType).append("\r\n")
            if (length >= 0) append("Content-Length: $length\r\n")
            reply.header("Content-Range")?.let { append("Content-Range: $it\r\n") }
            append("\r\n")
        }
        out.write(header.toByteArray())
        if (method == "GET") body.byteStream().copyTo(out)
        out.flush()
    }

    override fun close() {
        closed = true
        active.forEach(Call::cancel)
    }

    companion object {
        const val MIME = "application/vnd.apple.mpegurl"
        private const val MAX_REDIRECTS = 4
        private const val STREAM = "#EXT-X-STREAM-INF:"
        private val playlistStart = "#EXTM3U".encodeUtf8()
        private val tsSync = ByteString.of(0x47)
        private val codecs = Regex("""[:,]CODECS="([^"]+)"""")
        private val resolution = Regex("""[:,]RESOLUTION=(\d+)x(\d+)""")
        private val frameRate = Regex("""[:,]FRAME-RATE=([\d.]+)""")

        private fun compatibleVariant(line: String): Boolean {
            val formats = codecs.find(line)?.groupValues?.get(1) ?: return false
            val avc =
                formats
                    .split(',')
                    .map { it.trim() }
                    .firstOrNull {
                        it.startsWith("avc1.", true)
                    } ?: return false
            val (width, height) = resolution.find(line)?.destructured ?: return false
            val fps = frameRate.find(line)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            return compatibleWithLegacyCast(
                avc,
                width.toIntOrNull() ?: return false,
                height.toIntOrNull() ?: return false,
                fps,
            )
        }

        // YouTube may send MPEG-TS as generic binary data. Peek without consuming the packets.
        internal fun segmentMime(type: String, source: BufferedSource): String {
            if (
                type.substringBefore(';').trim().equals("application/octet-stream", true) &&
                    (0L..376L step 188L).all { source.rangeEquals(it, tsSync) }
            )
                return "video/mp2t"
            return type.ifBlank { "video/mp2t" }
        }

        private val playlistTags =
            setOf(
                "#EXT-X-MEDIA",
                "#EXT-X-I-FRAME-STREAM-INF",
                "#EXT-X-IMAGE-STREAM-INF",
                "#EXT-X-RENDITION-REPORT",
            )
        private val uriField = Regex("URI=\"([^\"]+)\"")
    }
}
