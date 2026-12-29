package de.ytab.playback

import de.ytab.core.Video
import de.ytab.youtube.Streams
import de.ytab.youtube.Subtitle
import de.ytab.youtube.Track
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class LivePlaybackTest {
    @Test
    fun shortHlsWindowNeverShowsRestartingElapsedTime() {
        for (elapsed in listOf(7L, 8, 9, 10, 11, 7)) {
            val clock =
                LiveClock()
                    .sample(30_000, elapsed * 1_000, 28_000, true, 10_000, 20_000, 21_000, true)
            assertFalse(clock.dvr)
            assertTrue(clock.atEdge)
            assertEquals(0L, clock.position)
            assertEquals(0L, clock.duration)
            assertEquals(0L, clock.buffered)
        }
        val unknown = LiveClock().sample(-1L, 0, 0, false, -1, -1, -1, true)
        assertNull(unknown.offsetMs)
        assertFalse(unknown.dvr)
    }

    @Test
    fun dvrProjectsOnlyThePlayableRangeAcrossRefreshPauseAndManualSeek() {
        val end = 14_400_000L
        val clock = LiveClock()
        fun sample(position: Long, offset: Long, seekable: Boolean = true) =
            clock.sample(end, position, end + 1000, seekable, end - 15_000, 15_000, offset, true)
        val start = sample(14_385_768, 20_609)
        assertTrue(start.dvr)
        assertTrue(start.atEdge)
        assertEquals(0L, start.offsetMs)
        assertEquals(start.position, start.duration)
        val playing = sample(14_387_796, 20_608)
        assertTrue(playing.atEdge)
        clock.manualSeek()
        val behind = sample(14_323_745, 82_549)
        assertFalse(behind.atEdge)
        assertEquals(61_940L, behind.offsetMs)
        assertEquals(behind.duration - behind.position, behind.offsetMs)
        assertEquals(behind.duration, behind.buffered)
        val paused = sample(14_318_745, 88_549)
        assertEquals(67_940L, paused.offsetMs)
        assertFalse(sample(500, 19_000, seekable = false).dvr)
    }

    @Test
    fun returnToLiveRecalibratesAtThePositionWherePlaybackActuallyResumes() {
        val clock = LiveClock()
        fun sample(offset: Long, ready: Boolean = true) =
            clock.sample(
                14_400_000L,
                14_381_918L,
                14_400_000L,
                true,
                14_385_000,
                15_000,
                offset,
                ready,
            )
        sample(20_000, ready = false)
        assertTrue(sample(23_361).atEdge)
        assertEquals(0L, sample(23_359).offsetMs)
        assertEquals(10_000L, sample(33_361).offsetMs)
    }

    private fun manifest(start: Long, sequence: Int, second: String) =
        """<MPD type="dynamic" availabilityStartTime="2026-01-01T10:00:00" timeShiftBufferDepth="PT60S"
             minimumUpdatePeriod="PT5S" yt:earliestMediaSequence="$sequence" yt:mpdResponseTime="2026-01-02T10:01:$second.200">
        <Period start="PT${start}S" yt:segmentIngestTime="2026-01-02T10:00:$second">
        <SegmentList presentationTimeOffset="${start}000" startNumber="$sequence" timescale="1000">
        <SegmentTimeline>${"""<S d="5000"/>""".repeat(12)}</SegmentTimeline></SegmentList>
        <AdaptationSet><Representation><SegmentList><SegmentURL media="sq/$sequence"/></SegmentList>
        </Representation></AdaptationSet></Period></MPD>"""

    @Test
    fun youtubeDvrKeepsAPeriodAndPreservesSegmentClockOnRefresh() {
        val dvr = YouTubeDvr()
        val initial = dvr.normalize(manifest(86400, 300, "00"))
        dvr.checkIndex(300, 12, 86_400_000_000L)
        val marker =
            """yt:cuepointTimeOffset="0" yt:cuepointDuration="60000" yt:cuepointIdentifier="sample" yt:cuepointContext="opaque" yt:cuepointEvent="start""""
        val shifted =
            dvr.normalize(
                manifest(86405, 301, "05")
                    .replaceFirst("""<S d="5000"/>""", """<S d="5000" $marker/>""")
            )
        assertTrue(marker in shifted)
        dvr.checkIndex(301, 12, 86_400_000_000L)
        assertThrows(UnsupportedLiveWindow::class.java) { dvr.checkIndex(300, 12, 86_400_000_000L) }
        assertThrows(UnsupportedLiveWindow::class.java) { dvr.checkIndex(301, 13, 86_400_000_000L) }
        assertThrows(UnsupportedLiveWindow::class.java) { dvr.checkIndex(301, 12, 86_405_000_000L) }
        for (xml in listOf(initial, shifted)) {
            assertTrue(xml.contains("""<Period start="PT0S""""))
            assertTrue(xml.contains("""availabilityStartTime="2026-01-02T10:00:00Z""""))
            assertTrue(xml.contains("""presentationTimeOffset="86400000""""))
        }
        assertTrue(initial.contains("""<S t="86400000" d="5000"/>"""))
        assertTrue(shifted.contains("""<S t="86405000" d="5000" $marker/>"""))
        assertTrue(shifted.contains("""<SegmentURL media="sq/301"/>"""))
    }

    @Test
    fun largeDvrTimelinesAcceptBoundedMarkersWithoutChangingTheirTimestamps() {
        val marker = """yt:cuepointIdentifier="sample" yt:cuepointTimeOffset="0""""
        val segment = """<S d="5000" $marker/>"""
        val input = manifest(86400, 300, "00")
            .replace("PT60S", "PT43200S")
            .replace("T10:01:00", "T22:00:00")
            .replace("""<S d="5000"/>""", segment.repeat(720))
        val dvr = YouTubeDvr()
        val normalized = dvr.normalize(input)
        assertTrue(normalized.contains("""<S t="86400000" d="5000" $marker/>"""))
        dvr.checkIndex(300, 8640, 86_400_000_000L)
        for (invalid in listOf(
            """yt:cuepoint="x"""",
            """yt:cuepointName="unclosed""",
            """yt:cuepointName="<bad"""",
            """yt:cuepointName="${"a".repeat(2049)}"""",
            """yt:cuepointName="a" r="100"""",
            List(9) { """yt:cuepointName="a"""" }.joinToString(" "),
        )) {
            assertThrows(UnsupportedLiveWindow::class.java) {
                YouTubeDvr().normalize(input.replaceFirst(marker, invalid))
            }
        }
    }

    @Test
    fun optionalDvrParsingStopsAtTheDeadlineAndEachRefreshGetsItsOwnBudget() {
        var clock = 0L
        val document = DvrDocument { clock }
        val stream = document.input("data")
        clock = 1_999_999_999L
        assertEquals('d'.code, stream.read())
        clock++
        assertTrue(assertThrows(UnsupportedLiveWindow::class.java) { stream.read(ByteArray(2)) }.timedOut)
        assertThrows(UnsupportedLiveWindow::class.java) { stream.read() }
        assertDoesNotThrow { DvrDocument { clock }.checkBudget() }
    }

    @Test
    fun liveStartupCanReuseHlsForDvrRejectionButNotForUnrelatedFailures() {
        val current = NowPlaying(phase = Phase.Buffering)
        val dvr = IOException(UnsupportedLiveWindow())
        assertTrue(current.reuseLivePlaylist(ErrorKind.Network, dvr))
        assertTrue(current.reuseLivePlaylist(ErrorKind.Source, UnsupportedLiveWindow(timedOut = true)))
        assertTrue(current.reuseLivePlaylist(ErrorKind.Expired, IOException()))
        assertFalse(current.copy(started = true).reuseLivePlaylist(ErrorKind.Expired, IOException()))
        assertFalse(current.copy(renderedFrame = true).reuseLivePlaylist(ErrorKind.Expired, IOException()))
        assertFalse(current.reuseLivePlaylist(ErrorKind.Network, IOException()))
        assertFalse(current.reuseLivePlaylist(ErrorKind.RateLimit, dvr))
        assertFalse(current.reuseLivePlaylist(ErrorKind.Unavailable, dvr))
    }

    @Test
    fun differentDashProfilesAreRejectedForHlsFallback() {
        val input = manifest(86400, 300, "00")
        for (xml in
            listOf(
                input.replace("dynamic", "static"),
                input.replace("86400000", "85300000"),
                input.replace("startNumber=\"300\"", "startNumber=\"299\""),
                input.replace("<S d=", "<S t=\"123\" d="),
                input.replace("</SegmentTimeline>", "<S d=\"5000\" r=\"10\"/></SegmentTimeline>"),
                input.replace("PT5S", "PT0S"),
                input.replace("T10:01:", "T11:01:"),
                input.replace("</Period>", "</Period><Period start=\"PT86460S\"/>"),
                "<!DOCTYPE MPD>" + input,
            )) {
            assertThrows(UnsupportedLiveWindow::class.java) { YouTubeDvr().normalize(xml) }
        }
    }

    @Test
    fun sameLanguageAndItagKeepTheirAudioIdentityAfterRenewal() {
        val normal =
            Track(
                "url",
                "audio/mp4",
                "mp4a.40.2",
                128000,
                0,
                0,
                "de",
                true,
                140,
                1000,
                "key1",
                "Deutsch",
                audioId = "de.1",
            )
        val described = normal.copy(audioId = "de.3", cacheKey = "key2", label = "Audiodeskription")
        val choices = listOf(normal, described)
        assertEquals(described, choices.matchingAudio(described.copy(cacheKey = "old")))
        val streams =
            Streams(
                Video("abcdefghijk", "Example"),
                choices,
                emptyList(),
                emptyList(),
                null,
                null,
                listOf(
                    Subtitle("a", "de", "Deutsch", ".de"),
                    Subtitle("b", "de", "Deutsch", "a.de", true),
                ),
            )
        assertEquals("de.3", streams.audioChoices(described).single { it.selected }.track?.audioId)
        val captions = streams.captionChoices("a.de")
        assertTrue(captions.single { it.selected }.automatic)
        assertFalse(streams.captionChoices(null).any { it.selected })
    }

    @Test
    fun downloadAndCastKeepEditionAcrossBitrateChangesAndRejectAmbiguousJobs() {
        val main =
            Track(
                "url",
                "audio/mp4",
                "mp4a.40.2",
                128000,
                0,
                0,
                "de",
                true,
                140,
                1000,
                "key1",
                "Deutsch",
                audioId = "de.1",
            )
        val described = main.copy(audioId = "de.3", cacheKey = "key2", label = "Audiodeskription")
        val opus =
            described.copy(itag = 251, cacheKey = "key3", codecs = "opus", mimeType = "audio/webm")
        val streams =
            Streams(
                Video("abcdefghijk", "Example"),
                listOf(main, described, opus),
                emptyList(),
                listOf(main),
                "hls",
                null,
                emptyList(),
            )
        assertEquals(described, streams.audio.transferAudio(140, described.edition))
        assertNull(streams.audio.transferAudio(140, "de"))
        assertEquals(main, listOf(main).transferAudio(140, "de"))
        assertNull(listOf(main).transferAudio(140, described.edition))
        val relay = streams.forCast(opus)
        assertEquals(listOf(described, opus), relay.audio)
        assertTrue(relay.muxed.isEmpty())
        assertNull(relay.hls)
        assertThrows(IllegalArgumentException::class.java) {
            streams.copy(audio = listOf(main)).forCast(opus)
        }
        val simple = streams.copy(audio = listOf(main))
        assertSame(simple, simple.forCast(main))
    }

    @Test
    fun liveStartsAtManifestDefaultUnlessExplicitlyRequestedAndCanChangeProtocol() = runBlocking {
        val stream =
            Streams(
                Video("abcdefghijk", "Broadcast"),
                emptyList(),
                emptyList(),
                emptyList(),
                "hls",
                "dash",
                emptyList(),
                live = true,
            )
        val current = NowPlaying(stream.video, Phase.Resolving)
        assertNull(stream.startPosition(current) { error("Live cannot resume history") })
        val requested = current.copy(position = 5000, explicitStart = true)
        assertEquals(5000L, stream.startPosition(requested) { error("Explicit live offset") })
        val renewed = requested.copy(streams = stream, position = 60_000)
        assertNull(stream.startPosition(renewed) { error("New live window") })
        assertEquals(60_000L, stream.copy(live = false).startPosition(current) { 60_000 })
        assertFalse(stream.useDash(false))
        assertTrue(stream.useDash(true))
        assertTrue(stream.copy(hls = null).useDash(false))
        assertFalse(stream.copy(dash = null).useDash(true))
    }
}
