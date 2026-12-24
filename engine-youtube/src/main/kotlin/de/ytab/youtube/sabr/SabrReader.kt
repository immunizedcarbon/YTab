package de.ytab.youtube.sabr

import de.ytab.youtube.FormatChangedException
import de.ytab.youtube.YoutubeHttp
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource

/**
 * Pull-based VOD reader. Only the current UMP frame is held while Media3 consumes the data.
 * Absolute offsets, not duration estimates, decide which bytes may enter the cache.
 */
internal class SabrReader(
    private val execute: (Request) -> Response,
    session: Session,
    selected: Rendition,
    start: Long,
    private val reload: (Session, String) -> Session,
) : Closeable {
    private val state = RequestState(session, selected)
    private var pending = 0
    private val headers = mutableMapOf<Int, Segment>()
    private var response: Response? = null
    private var offset = start
    private var requestStart = start
    private var emptyResponses = 0
    private var seeks = 0
    private var refreshes = 0
    private var requestCount = 0
    private var requestSize = 0L

    init {
        if (start !in 0..selected.track.length) throw IOException("Position past end of track")
        state.positionMs = estimate(start)
    }

    private fun estimate(at: Long): Long =
        ((at.toDouble() / state.selected.track.length * state.session.durationMs).toLong() - 1500)
            .coerceAtLeast(0)

    fun read(buffer: ByteArray, start: Int, count: Int): Int {
        if (count == 0) return 0
        while (pending == 0) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            if (offset >= state.selected.track.length) return -1
            if (response == null) {
                if (state.ended) throw IOException("SABR track ended early")
                next()
                continue
            }
            val source = response!!.body.source()
            if (source.exhausted()) {
                finish()
                continue
            }
            val part = source.part()
            requestSize += part.size
            if (++requestCount > 32768 || requestSize > 192L * 1024 * 1024)
                throw IOException("SABR response limit")
            when (part.type) {
                20 -> header(Segment(Proto(part.readPayload())))
                21 -> media(source, part.size)
                22 -> complete(part.readPayload())
                else -> part.control()?.let(state::observe)
            }
        }
        // Drain this frame straight from OkHttp's buffer, never crossing its checked boundary.
        val read = response!!.body.source().read(buffer, start, minOf(count, pending))
        if (read < 0) throw IOException("Truncated SABR frame")
        pending -= read
        return read
    }

    private fun header(segment: Segment) {
        if (segment.videoId.isNotBlank() && segment.videoId != state.session.videoId) return
        if (!state.selected.format.matches(segment.format)) return
        if (segment.offset > offset) {
            // A VBR time estimate landed after the requested byte. Reposition earlier and
            // discard the overlap. Never expose a gap to the progressive extractor.
            if (++seeks > 5 || state.positionMs == 0L) throw IOException("SABR byte range gap")
            val correction = (estimate(segment.offset) - estimate(offset)).coerceAtLeast(1_000)
            val position = (segment.startMs - correction - 1_000L * seeks).coerceAtLeast(0)
            state.positionMs = if (seeks == 5) 0 else minOf(state.positionMs - 1, position)
            closeResponse()
            return
        }
        headers[segment.id] = segment
    }

    private fun media(source: BufferedSource, size: Int) {
        if (size == 0) throw IOException("Missing media header ID")
        val length = size - 1L
        val segment = headers[source.readByte().toInt() and 255]
        if (segment == null) {
            source.skip(length)
            return
        }
        val from = segment.offset + segment.consumed
        if (
            from > offset ||
                length > state.selected.track.length - from ||
                (segment.size > 0 && length > segment.size - segment.consumed)
        )
            throw IOException("SABR segment outside expected range")
        segment.consumed += length
        val skipped = minOf(offset - from, length)
        source.skip(skipped)
        pending = (length - skipped).toInt()
        offset += pending
    }

    private fun complete(bytes: ByteArray) {
        if (bytes.isEmpty()) throw IOException("Missing end marker")
        val segment = headers.remove(bytes[0].toInt() and 255) ?: return
        if (segment.size > 0 && segment.size != segment.consumed)
            throw IOException("Truncated SABR segment")
        state.append(segment)
    }

    private fun finish() {
        if (headers.isNotEmpty()) throw IOException("Incomplete SABR response")
        closeResponse()
        if (offset == requestStart) {
            if (++emptyResponses > 5) throw IOException("SABR stalled")
        } else {
            emptyResponses = 0
        }
        // A pending challenge initially returns valid media, then just backoff policies.
        // Obtain the proof while those first seconds are still buffered.
        YoutubeHttp.lastSabrStatus =
            "${state.session.client.name} protection=${state.protection} endMs=${state.positionMs} empty=$emptyResponses"
        val pending =
            state.protection == 2 &&
                state.session.token == null &&
                state.session.durationMs > 50_000 &&
                (state.positionMs >= 8000 || emptyResponses > 0)
        if (pending || state.protection >= 3 || (state.protection == 2 && emptyResponses >= 2)) {
            if (state.session.token == null) state.reload = ""
            else throw IOException("YouTube attestation required")
        }
    }

    private fun next() {
        if (state.waitMs > 0) {
            try {
                Thread.sleep(state.waitMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
            state.waitMs = 0
        }
        state.reload?.let { token ->
            if (++refreshes > 2) throw IOException("SABR refresh exhausted")
            val fresh =
                try {
                    reload(state.session, token)
                } catch (e: IOException) {
                    YoutubeHttp.lastSabrStatus =
                        "Refresh failed ${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName}"
                    throw e
                }
            val next =
                fresh.renditions.firstOrNull { it.track.cacheKey == state.selected.track.cacheKey }
            if (next == null || next.track.length != state.selected.track.length) {
                val alternatives =
                    fresh.renditions
                        .filter { it.audio == state.selected.audio }
                        .map { it.track.itag }
                        .distinct()
                        .take(32)
                val old = state.selected.track.itag
                val cause =
                    when {
                        old !in alternatives -> "absent"
                        next == null -> "identity"
                        else -> "length"
                    }
                YoutubeHttp.lastSabrStatus =
                    "Format changed itag=$old cause=$cause choices=$alternatives"
                throw FormatChangedException()
            }
            if (state.session.client.id != fresh.client.id) state.resetClient()
            state.selected = next
            state.session = fresh
            state.url = fresh.url
            state.protection = 0
            state.reload = null
        }
        val url =
            state.url
                .toHttpUrl()
                .newBuilder()
                .setQueryParameter("rn", (state.requestNumber++).toString())
                .build()
        val origin =
            if (state.session.client.id == 2) "https://m.youtube.com" else "https://www.youtube.com"
        val request =
            Request.Builder()
                .url(url)
                .header("User-Agent", state.session.client.userAgent)
                .header("Origin", origin)
                .header("Referer", "$origin/")
                .header("Accept", "application/vnd.yt-ump")
                .header("Accept-Encoding", "identity")
                .post(state.body().toRequestBody("application/x-protobuf".toMediaType()))
                .build()
        val result = execute(request)
        if (!result.isSuccessful) {
            result.close()
            if (result.code in listOf(403, 410) && refreshes < 2) {
                state.reload = ""
                return
            }
            throw IOException("SABR HTTP ${result.code}")
        }
        requestCount = 0
        requestSize = 0
        requestStart = offset
        response = result
    }

    private fun closeResponse() {
        response?.close()
        response = null
        headers.clear()
    }

    override fun close() {
        closeResponse()
        pending = 0
    }
}
