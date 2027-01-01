package de.ytab.youtube.sabr

import de.ytab.youtube.FormatChangedException
import de.ytab.youtube.SabrStalledException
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
    private val start: Long,
    private val reload: (Session, String) -> Session,
) : Closeable {
    private val state = RequestState(session, selected)
    private var pending = 0
    private val headers = mutableMapOf<Int, Segment>()
    private var response: Response? = null
    private var offset = start
    private var requestStart = start
    private var emptyResponses = 0
    private var stalledResponses = 0
    private var prerollBytes = 0L
    private var prerollEnd = 0L
    private var prerollMs = 0L
    private var approaching = false
    private var jumpedForward = false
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
            // A forward correction can overshoot. Resume at the last verified boundary.
            val earlier =
                when {
                    seeks == 5 -> 0L
                    offset == start && prerollMs in 1L until state.positionMs -> prerollMs
                    else -> minOf(state.positionMs - 1, position)
                }
            state.reposition(earlier)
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
        if (offset == start) {
            prerollBytes += skipped
            if (prerollBytes > 16L * 1024 * 1024) throw SabrStalledException()
        }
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
        if (!segment.init && segment.consumed > 0 && offset == start) {
            val end = segment.offset + segment.consumed
            if (end > prerollEnd) {
                approaching = true
                prerollEnd = end
                prerollMs = state.positionMs
            }
        }
    }

    private fun finish() {
        if (headers.isNotEmpty()) throw IOException("Incomplete SABR response")
        closeResponse()
        if (offset == requestStart) {
            // A VBR seek can consume several full responses before reaching the first
            // requested byte. Repeated segments must not renew this allowance.
            emptyResponses++
            stalledResponses = if (approaching) 0 else stalledResponses + 1
            if (stalledResponses >= 6 || emptyResponses >= 24) throw SabrStalledException()
        } else {
            emptyResponses = 0
            stalledResponses = 0
        }
        // A pending challenge initially returns valid media, then just backoff policies.
        // Obtain the proof while those first seconds are still buffered.
        val pending =
            state.protection == 2 &&
                state.session.token == null &&
                state.session.durationMs > 50_000 &&
                (state.positionMs >= 8000 || emptyResponses > 0)
        if (pending || state.protection >= 3 || (state.protection == 2 && emptyResponses >= 2)) {
            if (state.session.token == null) state.reload = ""
            else throw IOException("YouTube attestation required")
        }
        if (
            approaching && offset == start && !jumpedForward && seeks == 0 &&
                state.reload == null && state.positionMs == prerollMs && prerollMs > 0
        ) {
            // Try one conservative jump for a distant target, then read sequentially.
            val step = estimate(start - prerollEnd) / 2
            if (step >= 4000 && prerollMs < state.session.durationMs - step) {
                state.reposition(prerollMs + step)
                jumpedForward = true
            }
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
            val fresh = reload(state.session, token)
            val next =
                fresh.renditions.firstOrNull { it.track.cacheKey == state.selected.track.cacheKey }
            if (next == null || next.track.length != state.selected.track.length) {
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
        approaching = false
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
