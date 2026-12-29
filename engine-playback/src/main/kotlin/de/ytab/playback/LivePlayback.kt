package de.ytab.playback

import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/** Relative positions in small HLS windows jump backwards on every playlist refresh. */
internal data class LiveWindow(
    val duration: Long,
    val position: Long,
    val buffered: Long,
    val offsetMs: Long?,
    val atEdge: Boolean,
) {
    val dvr
        get() = duration > 0
}

/**
 * A user's live edge is where Media3 starts actually playing. The currentLiveOffset at that point
 * includes origin latency, segment alignment and startup buffering. Remember it once, never on a
 * manual seek or a pause. Project the same edge onto each refreshed window so scrubbing by 60 s and
 * returning to LIVE use the same time base.
 */
internal class LiveClock(startAtDefault: Boolean = true) {
    private var calibrating = startAtDefault
    private var latencyMs: Long? = null

    fun manualSeek() {
        calibrating = false
    }

    fun sample(
        duration: Long,
        position: Long,
        buffered: Long,
        seekable: Boolean,
        defaultPosition: Long,
        targetOffset: Long,
        liveOffset: Long,
        ready: Boolean,
    ): LiveWindow {
        if (!seekable || duration < 60_000 || defaultPosition !in 30_000..duration)
            return LiveWindow(0, 0, 0, null, true)
        val at = position.coerceIn(0, duration)
        val target = targetOffset.takeIf { it in 0..duration } ?: (duration - defaultPosition)
        val raw = liveOffset.takeIf { it in 0..(duration + 120_000L) }
        if (calibrating && ready) {
            calibrating = false
            if (
                raw != null &&
                    kotlin.math.abs(defaultPosition - at) <= 15_000 &&
                    raw <= target + 15_000
            )
                latencyMs = raw
        }
        // Never project outside the manifest or far from its actual safe default.
        val projected = raw?.let { at + it - (latencyMs ?: target) }
        val end =
            projected
                ?.takeIf { kotlin.math.abs(it - defaultPosition) <= 15_000 }
                ?.coerceIn(1, duration) ?: defaultPosition
        val behind = (end - at).coerceAtLeast(0)
        val edge = behind <= 5_000
        val visible = if (edge) end else at
        return LiveWindow(end, visible, buffered.coerceIn(visible, end), end - visible, edge)
    }
}

internal class UnsupportedLiveWindow(val timedOut: Boolean = false) :
    IOException("Unsupported live DVR timeline")

internal fun NowPlaying.reuseLivePlaylist(reason: ErrorKind, error: Throwable): Boolean =
    when (reason) {
        ErrorKind.Expired -> !started && !renderedFrame
        ErrorKind.Source, ErrorKind.Network ->
            generateSequence(error) { it.cause }.any { it is UnsupportedLiveWindow }
        else -> false
    }

/** Limit time spent parsing optional DVR data, independently of the network transfer. */
internal class DvrDocument(
    private val clock: () -> Long = System::nanoTime,
) {
    private val start = clock()

    fun checkBudget() {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
        if (clock() - start >= 2_000_000_000L) throw UnsupportedLiveWindow(timedOut = true)
    }

    fun input(xml: String): ByteArrayInputStream =
        object : ByteArrayInputStream(xml.encodeToByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                checkBudget()
                return super.read(bytes, offset, length)
            }

            override fun read(): Int {
                checkBudget()
                return super.read()
            }
        }
}

/**
 * One YouTube SegmentList variant changes Period.start on every refresh. The same number is
 * repeated as presentationTimeOffset in milliseconds, with no first S@t. Anchor both presentation
 * timestamps and the explicit segment timeline to the first response. The resulting DASH period has
 * a stable origin; its available interval still slides forward.
 */
internal class YouTubeDvr {
    private var firstOffset: Long? = null
    private var firstIngest: Instant? = null
    private var firstSequence = 0L
    private var segmentCount = 0L

    // Never give a new regex matcher the entire multi-megabyte document for each marker.
    private fun afterCuepoint(xml: String, from: Int): Int {
        var index = from
        while (index < xml.length && (xml[index] in 'A'..'Z' || xml[index] in 'a'..'z')) {
            if (++index - from > 48) throw UnsupportedLiveWindow()
        }
        if (index == from || !xml.startsWith("=\"", index)) throw UnsupportedLiveWindow()
        index += 2
        val limit = index + 2048
        while (index < xml.length && index <= limit) {
            when (xml[index++]) {
                '"' -> return index
                '<' -> throw UnsupportedLiveWindow()
            }
        }
        throw UnsupportedLiveWindow()
    }

    // Media3 uses the SegmentURL count to index a separately parsed timeline. Require
    // each audio and video representation to address the same entries and clock.
    fun checkIndex(first: Long, count: Long, offsetUs: Long) {
        val origin = firstOffset ?: throw UnsupportedLiveWindow()
        if (first != firstSequence || count != segmentCount || offsetUs != origin * 1_000)
            throw UnsupportedLiveWindow()
    }

    // Keep the accepted form narrow. In particular S@r would expand during MPD parsing,
    // and a later S@t could silently reset an already shifted timeline.
    private fun timelineDuration(xml: String, document: DvrDocument): Long {
        val prefix = "<SegmentTimeline>"
        var index = xml.indexOf(prefix) + prefix.length
        var length = 0L
        var count = 0
        while (xml.startsWith("<S d=\"", index)) {
            index += 6
            val end = xml.indexOf('"', index)
            if (end !in index + 1..index + 6 || ++count > 86_400) throw UnsupportedLiveWindow()
            if (count % 256 == 0) document.checkBudget()
            val duration = xml.substring(index, end).toLongOrNull() ?: throw UnsupportedLiveWindow()
            if (duration !in 100..60_000) throw UnsupportedLiveWindow()
            length += duration
            // Some S elements carry YouTube cue markers. Retain the opaque metadata while
            // excluding DASH repeat counts, extra timestamps and arbitrary XML.
            index = end + 1
            var markers = 0
            while (xml.startsWith(" yt:cuepoint", index)) {
                if (++markers > 8) throw UnsupportedLiveWindow()
                index = afterCuepoint(xml, index + " yt:cuepoint".length)
            }
            if (!xml.startsWith("/>", index)) throw UnsupportedLiveWindow()
            index += 2
        }
        if (!xml.startsWith("</SegmentTimeline>", index) || length !in 60_000..86_400_000)
            throw UnsupportedLiveWindow()
        segmentCount = count.toLong()
        return length
    }

    fun normalize(xml: String, document: DvrDocument = DvrDocument()): String {
        val head = xml.take(4096)
        if (
            !head.contains("yt:earliestMediaSequence=") ||
                !head.contains("type=\"dynamic\"") ||
                !head.contains("<SegmentTimeline><S d=\"") ||
                xml.contains("<!DOCTYPE") ||
                xml.contains("<UTCTiming") ||
                xml.contains("<Location") ||
                xml.contains("<SegmentTemplate") ||
                xml.indexOf("<Period") != xml.lastIndexOf("<Period") ||
                xml.indexOf("<SegmentTimeline") != xml.lastIndexOf("<SegmentTimeline")
        )
            throw UnsupportedLiveWindow()
        fun attribute(name: String): String {
            val value = head.substringAfter("$name=\"", "").substringBefore('"')
            return value.takeIf { it.length in 1..64 } ?: throw UnsupportedLiveWindow()
        }
        fun time(name: String): Instant {
            val value = attribute(name)
            return try {
                Instant.parse(value.removeSuffix("Z") + "Z").also {
                    if (it.epochSecond !in 0L..4_102_444_800L) throw UnsupportedLiveWindow()
                }
            } catch (_: DateTimeParseException) {
                throw UnsupportedLiveWindow()
            }
        }
        fun duration(name: String): Long =
            try {
                Duration.parse(attribute(name)).toMillis()
            } catch (_: DateTimeParseException) {
                throw UnsupportedLiveWindow()
            } catch (_: ArithmeticException) {
                throw UnsupportedLiveWindow()
            }

        val pto =
            attribute("presentationTimeOffset").toLongOrNull() ?: throw UnsupportedLiveWindow()
        val sequence = attribute("startNumber").toLongOrNull() ?: throw UnsupportedLiveWindow()
        val depth = duration("timeShiftBufferDepth")
        if (
            pto !in 0..100_000_000_000L ||
                duration("start") != pto ||
                attribute("timescale") != "1000" ||
                sequence !in 0..100_000_000_000L ||
                sequence.toString() != attribute("yt:earliestMediaSequence") ||
                depth !in 60_000..86_400_000 ||
                duration("minimumUpdatePeriod") !in 1_000..60_000 ||
                !head.contains("<Period start=\"") ||
                !head.contains("<SegmentList presentationTimeOffset=\"")
        )
            throw UnsupportedLiveWindow()
        val ingest = time("yt:segmentIngestTime")
        val response = time("yt:mpdResponseTime")
        val span = timelineDuration(xml, document)
        val age = Duration.between(ingest, response).toMillis()
        val origin = firstOffset ?: pto
        val epoch = firstIngest ?: ingest
        if (
            pto < origin ||
                span > depth + 60_000 ||
                age !in span - 15_000..span + 60_000 ||
                kotlin.math.abs(Duration.between(epoch, ingest).toMillis() - (pto - origin)) >
                    15_000
        )
            throw UnsupportedLiveWindow()
        firstOffset = origin
        firstIngest = epoch
        firstSequence = sequence
        val originalDate = attribute("availabilityStartTime")
        val start = attribute("start")
        val aligned =
            head
                .replaceFirst(
                    "availabilityStartTime=\"$originalDate\"",
                    "availabilityStartTime=\"$epoch\"",
                )
                .replaceFirst(
                    "<Period start=\"$start\"",
                    "<UTCTiming schemeIdUri=\"urn:mpeg:dash:utc:direct:2014\" value=\"$response\"/><Period start=\"PT0S\"",
                )
                .replaceFirst(
                    "presentationTimeOffset=\"$pto\"",
                    "presentationTimeOffset=\"$origin\"",
                )
                .replaceFirst("<SegmentTimeline><S d=", "<SegmentTimeline><S t=\"$pto\" d=")
        return aligned + xml.substring(head.length)
    }
}
