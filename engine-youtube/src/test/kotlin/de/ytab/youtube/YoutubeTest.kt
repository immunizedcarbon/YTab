package de.ytab.youtube

import de.ytab.core.Video
import de.ytab.youtube.sabr.Control
import de.ytab.youtube.sabr.FormatId
import de.ytab.youtube.sabr.Proto
import de.ytab.youtube.sabr.Rendition
import de.ytab.youtube.sabr.SabrReader
import de.ytab.youtube.sabr.Session
import de.ytab.youtube.sabr.control
import de.ytab.youtube.sabr.encode
import de.ytab.youtube.sabr.part
import java.io.IOException
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.ByteString.Companion.toByteString
import okio.buffer
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class YoutubeTest {
    private val id = "jNQXAC9IVRw"

    /** Public watch response, reduced to track fields. No signed URLs or real session config. */
    @Test
    fun watchResponseBuildsOneSessionAndSkipsDynamicRangeDuplicates() {
        val response =
            requireNotNull(javaClass.getResourceAsStream("/youtube/player-vod.json"))
                .bufferedReader()
                .use { JSONObject(it.readText()) }
        val result = PlayerResponse.parse(id, response, Client.Web)
        val streams = result.streams
        assertEquals(19_000L, streams.video.durationMs)
        assertFalse(streams.live)
        assertEquals(3, requireNotNull(result.session).renditions.size)
        assertEquals(setOf(140, 251), streams.audio.map { it.itag }.toSet())
        val aac = streams.audio.single { it.itag == 140 }
        assertEquals(309288L, aac.length)
        assertEquals(2, aac.channels)
        val video = streams.videoOnly.single()
        assertEquals(134, video.itag)
        assertEquals(0L..738L, video.initRange)
        assertEquals(739L..806L, video.indexRange)
        // Without session config or direct URLs these rows cannot be streamed.
        response.remove("playerConfig")
        assertThrows(IOException::class.java) { PlayerResponse.parse(id, response, Client.Web) }
    }

    @Test
    fun deepLinksKeepOffsetsAndRejectUnrelatedDomains() {
        for (link in
            listOf(
                "youtu.be/$id?t=1h2m3s",
                "www.youtube.com/watch?v=$id&t=3723",
                "https://m.youtube.com/live/$id?start=3723",
            )) {
            assertEquals(YoutubeLink(id, null, 3_723_000), YoutubeLinks.parse(link))
        }
        assertEquals(
            YoutubeLink(id, null, 3_723_000, short = true),
            YoutubeLinks.parse("youtube.com/shorts/$id#t=01:02:03"),
        )
        assertEquals(
            YoutubeLink(null, "PLabc", 0),
            YoutubeLinks.parse("youtube.com/playlist?list=PLabc"),
        )
        assertEquals(
            YoutubeLink(id, "PLabc", 1234),
            YoutubeLinks.parse("youtube.com/watch?v=$id&list=PLabc&t=1.234"),
        )
        assertNull(YoutubeLinks.parse("https://youtube.com.example.org/watch?v=$id"))
        assertNull(YoutubeLinks.parse("https://youtube.com@evil.example/watch?v=$id"))
    }

    @Test
    fun compactUmpFramesDecodeReloadAndBothSelectableLayouts() {
        val token = "z".repeat(145)
        val reload = encode { message(1) { text(1, token) } }
        val choices = encode {
            message(1) { int(1, 137) }
            message(5) {
                message(1) {
                    int(1, 251)
                    text(3, "original")
                }
            }
            text(3, id)
        }
        val wire =
            Buffer()
                .writeByte(46)
                .writeByte(128 or (reload.size and 63))
                .writeByte(reload.size shr 6)
                .write(reload)
                .writeByte(51)
                .writeByte(choices.size)
                .write(choices)
        assertEquals(token, (wire.part().control() as Control.Reload).token)
        val formats = wire.part().control() as Control.Selectable
        assertEquals(id, formats.videoId)
        assertEquals(137, formats.video.single().itag)
        assertEquals(FormatId(251, 0, "original"), formats.audio.single())
        assertTrue(wire.exhausted())
    }

    @Test
    fun malformedWireFailsBeforeAllocatingPayload() {
        assertThrows(IOException::class.java) {
            Buffer().writeByte(51).writeByte(240).writeIntLe(Int.MAX_VALUE).part()
        }
        assertThrows(IOException::class.java) {
            Buffer().writeByte(46).writeByte(4).writeByte(0).part()
        }
        assertThrows(IOException::class.java) { Proto(byteArrayOf(10, 4, 1)) }
    }

    private fun session(length: Long, durationMs: Long = 5000): Session {
        fun rendition(itag: Int, mime: String) =
            Rendition(
                Track("", mime, "", 128000, 0, 0, null, true, itag, length, "track-$itag", ""),
                FormatId(itag, 1, ""),
                "",
            )
        return Session(
            id,
            durationMs,
            "https://example.googlevideo.com/videoplayback",
            byteArrayOf(1),
            Client.Android,
            null,
            listOf(rendition(140, "audio/mp4"), rendition(137, "video/mp4")),
        )
    }

    private fun Buffer.frame(type: Int, body: ByteArray): Buffer {
        writeByte(type)
        if (body.size < 128) writeByte(body.size) else writeByte(240).writeIntLe(body.size)
        return write(body)
    }

    private fun Request.response(bytes: ByteArray) =
        Response.Builder()
            .code(200)
            .message("OK")
            .request(this)
            .protocol(Protocol.HTTP_2)
            .body(bytes.inputStream().source().buffer().asResponseBody())
            .build()

    private fun videoSegment(offset: Int, timeMs: Long): ByteArray =
        Buffer()
            .frame(
                20,
                encode {
                    int(1, 1)
                    int(3, 137)
                    int(6, offset.toLong())
                    int(9, offset / 2L)
                    int(11, timeMs)
                    int(12, 1000)
                    int(14, 2)
                },
            )
            .frame(21, byteArrayOf(1, offset.toByte(), (offset + 1).toByte()))
            .frame(22, byteArrayOf(1))
            .readByteArray()

    @Test
    fun seekAcceptsLongPrerollOnlyFromAdvancingVideoSegments() {
        val session = session(20, 10_000)
        var calls = 0
        val execute: (Request) -> Response = {
            check(calls < 10)
            val index = calls++
            it.response(videoSegment(index * 2, index * 1000L))
        }
        SabrReader(execute, session, session.renditions.last(), 17) { _, _ -> error("Reload") }
            .use {
                val data = ByteArray(3)
                assertEquals(1, it.read(data, 0, 3))
                assertEquals(2, it.read(data, 1, 2))
                assertArrayEquals(byteArrayOf(17, 18, 19), data)
                assertEquals(-1, it.read(data, 0, 1))
            }
        assertEquals(10, calls)
    }

    @Test
    fun repeatedPrerollAndTinyAdvancesAreBounded() {
        fun requests(repeat: Boolean): Int {
            val session = session(100)
            var calls = 0
            val execute: (Request) -> Response = {
                check(calls < 25)
                val offset = if (repeat) 0 else calls * 2
                calls++
                it.response(videoSegment(offset, 0))
            }
            SabrReader(execute, session, session.renditions.last(), 99) { _, _ -> error("Reload") }
                .use {
                    val error =
                        assertThrows(SabrStalledException::class.java) { it.read(ByteArray(1), 0, 1) }
                    assertEquals("SABR stalled", error.message)
                }
            return calls
        }
        assertEquals(7, requests(true))
        assertEquals(24, requests(false))
    }

    @Test
    fun repeatedLargePrerollHitsByteBudgetBeforeStallCount() {
        val session = session(32L * 1024 * 1024)
        val header = encode {
            int(1, 1)
            int(3, 137)
            int(14, 3L * 1024 * 1024)
        }
        val bytes =
            Buffer()
                .frame(20, header)
                .frame(21, ByteArray(3 * 1024 * 1024 + 1).apply { this[0] = 1 })
                .frame(22, byteArrayOf(1))
                .readByteArray()
        var calls = 0
        val execute: (Request) -> Response = {
            check(++calls <= 6)
            it.response(bytes)
        }
        SabrReader(execute, session, session.renditions.last(), 20L * 1024 * 1024) { _, _ ->
                error("Reload")
            }
            .use {
                assertThrows(SabrStalledException::class.java) { it.read(ByteArray(1), 0, 1) }
            }
        assertEquals(6, calls)
    }

    private fun Request.sabrBody(): Proto {
        val buffer = Buffer()
        requireNotNull(body).writeTo(buffer)
        return Proto(buffer.readByteArray())
    }

    @Test
    fun forwardCorrectionThatOvershootsResumesAtLastCompleteSegment() {
        val session = session(100, 100_000)
        val positions = mutableListOf<Long>()
        val ranges = mutableListOf<Int>()
        val execute: (Request) -> Response = { request ->
            val body = request.sabrBody()
            positions += requireNotNull(body.message(1)).number(28)
            ranges += body.messages(3).size
            request.response(
                when (positions.size) {
                    1 -> videoSegment(10, 20_000)
                    2 -> videoSegment(86, 54_000)
                    3 -> videoSegment(12, 21_000)
                    4 -> videoSegment(80, 52_000)
                    else -> error("Unexpected request")
                }
            )
        }
        SabrReader(execute, session, session.renditions.last(), 81) { _, _ -> error("Reload") }
            .use {
                val result = ByteArray(1)
                assertEquals(1, it.read(result, 0, 1))
                assertEquals(81, result.single().toInt())
            }
        assertEquals(79_500L, positions.first())
        assertTrue(positions[1] in 21_001L until 79_500L)
        assertEquals(listOf(21_000L, 22_000L), positions.takeLast(2))
        assertEquals(listOf(1, 1, 1, 2), ranges)
    }

    @Test
    fun backwardCorrectionDoesNotAdvertiseTheDiscardedVideoRange() {
        val session = session(20)
        val ranges = mutableListOf<Int>()
        val execute: (Request) -> Response = { request ->
            ranges += request.sabrBody().messages(3).size
            request.response(
                when (ranges.size) {
                    1 -> videoSegment(10, 2000)
                    2 -> videoSegment(18, 4000)
                    3 -> videoSegment(16, 3000)
                    else -> error("Unexpected request")
                }
            )
        }
        SabrReader(execute, session, session.renditions.last(), 17) { _, _ -> error("Reload") }
            .use {
                val data = ByteArray(1)
                assertEquals(1, it.read(data, 0, 1))
                assertEquals(17, data.single().toInt())
            }
        assertEquals(listOf(1, 2, 1), ranges)
    }

    @Test
    fun largeMediaFrameSupportsPartialReadsAndChecksLengthBeforeReturningData() {
        val data = ByteArray(32_769) { it.toByte() }
        val session = session(data.size.toLong())
        val offset = 8193L
        fun reader(declared: Long = data.size.toLong(), truncate: Boolean = false): SabrReader {
            val header = encode {
                int(1, 1)
                int(3, 140)
                int(14, declared)
            }
            val wire =
                Buffer()
                    .frame(20, header)
                    .frame(21, byteArrayOf(1) + data)
            val bytes =
                if (truncate) wire.readByteArray(wire.size - 1)
                else wire.frame(22, byteArrayOf(1)).readByteArray()
            return SabrReader({ it.response(bytes) }, session, session.renditions.first(), offset) {
                _, _ ->
                error("Unexpected reload")
            }
        }
        reader().use { source ->
            val result = ByteArray(data.size - offset.toInt())
            var read = 0
            while (read < result.size) {
                val count = source.read(result, read, minOf(237, result.size - read))
                assertTrue(count > 0)
                read += count
            }
            assertArrayEquals(data.copyOfRange(offset.toInt(), data.size), result)
            assertEquals(-1, source.read(result, 0, 1))
        }
        reader(data.size - 1L).use { source ->
            assertThrows(IOException::class.java) { source.read(ByteArray(1), 0, 1) }
        }
        reader(truncate = true).use { source ->
            assertThrows(IOException::class.java) { source.read(ByteArray(1), 0, 1) }
        }
    }

    @Test
    fun exactByteSeekSurvivesPlayerReloadAndSkipsOtherTracks() {
        val session = session(5)
        val audio = session.renditions.first()
        val first = Buffer().frame(46, encode { message(1) { text(1, "resume") } })
        val second =
            Buffer()
                .frame(
                    20,
                    encode {
                        int(1, 1)
                        int(3, 137)
                    },
                )
                .frame(21, byteArrayOf(1, 99))
                .frame(22, byteArrayOf(1))
                .frame(
                    20,
                    encode {
                        int(1, 2)
                        int(3, 140)
                        int(14, 5)
                    },
                )
                .frame(21, byteArrayOf(2, 1, 2))
                .frame(21, byteArrayOf(2, 3))
                .frame(99, byteArrayOf(9, 8, 7))
                .frame(21, byteArrayOf(2, 4, 5))
                .frame(22, byteArrayOf(2))
        var sent = 0
        val execute: (Request) -> Response = { request ->
            val bytes = (if (sent++ == 0) first else second).readByteArray()
            request.response(bytes)
        }
        SabrReader(execute, session, audio, 2) { old, token ->
                assertEquals("resume", token)
                old
            }
            .use {
                val result = ByteArray(3)
                assertEquals(1, it.read(result, 0, 3))
                assertEquals(2, it.read(result, 1, 2))
                assertArrayEquals(byteArrayOf(3, 4, 5), result)
                assertEquals(-1, it.read(result, 0, 3))
            }
        assertEquals(2, sent)
    }

    @Test
    fun replacementLadderSurvivesReresolveAndLateAndroidLookup() {
        var time = 0L
        val cache = ResolutionCache { time }
        fun player(client: Client, itag: Int, token: ByteArray?): Resolution {
            val video = Video(id, "Test")
            val track =
                Track("", "video/mp4", "", 0, 1080, 30, null, true, itag, 5000, "key-$itag", "")
            val rendition = Rendition(track, FormatId(itag, 1, ""), "")
            val streams =
                Streams(video, emptyList(), listOf(track), emptyList(), null, null, emptyList())
            return Resolution(
                streams,
                Session(id, 5000, "", byteArrayOf(), client, token, listOf(rendition)),
            )
        }
        val android = player(Client.Android, 399, null)
        val mobile = player(Client(2, "MWEB", "1", ""), 137, byteArrayOf(1))
        cache.remember(android)
        assertNull(cache.web(id))
        cache.remember(mobile)
        assertSame(mobile, cache.remember(android))
        assertEquals(137, cache.web(id)?.streams?.videoOnly?.single()?.itag)
        assertSame(mobile.session, cache.current(id))
        time += 601_000_000_000L
        assertNull(cache.web(id))
        assertSame(android, cache.remember(android))
    }

    @Test
    fun originalAudioOutranksHigherBitrateLocalizedDefault() {
        fun audio(language: String, kind: String, bitrate: Int) =
            json(
                "url" to "https://example.googlevideo.com/videoplayback",
                "itag" to 140,
                "mimeType" to "audio/mp4",
                "bitrate" to bitrate,
                "xtags" to
                    encode {
                        message(1) {
                            text(1, "acont")
                            text(2, kind)
                        }
                    }
                        .toByteString()
                        .base64Url(),
                "audioTrack" to
                    json(
                        "id" to "$language.4",
                        "displayName" to language,
                        "audioIsDefault" to (kind == "dubbed"),
                    ),
            )
        val data =
            json(
                "videoDetails" to json("videoId" to id, "title" to "Test"),
                "streamingData" to
                    json(
                        "adaptiveFormats" to
                            JSONArray()
                                .put(audio("de", "dubbed", 192000))
                                .put(audio("ja", "original", 128000))
                    ),
            )
        val tracks = PlayerResponse.parse(id, data, Client.Ios).streams.audio
        assertEquals("ja", tracks.first().language)
        assertFalse(tracks.last().original)
        val surround = tracks.first().copy(channels = 6, bitrate = 390_000, codecs = "mp4a.40.2")
        val stereo = tracks.first().copy(channels = 2, bitrate = 155_000, codecs = "opus")
        assertEquals(stereo, listOf(surround, tracks.last(), stereo).originalFirst().first())
    }

    @Test
    fun playbackRetainsDistinctAudioAndCaptionIdsInOneLanguage() {
        fun audio(id: String) =
            json(
                "url" to "https://example.googlevideo.com/videoplayback",
                "itag" to 140,
                "mimeType" to "audio/mp4",
                "audioTrack" to json("id" to id, "displayName" to "Deutsch"),
            )
        fun caption(id: String, kind: String) =
            json(
                "baseUrl" to "https://www.youtube.com/api/timedtext?fmt=json3",
                "languageCode" to "de",
                "vssId" to id,
                "kind" to kind,
            )
        val data =
            json(
                "videoDetails" to json("videoId" to id, "title" to "Test"),
                "streamingData" to
                    json("adaptiveFormats" to JSONArray().put(audio("de.1")).put(audio("de.3"))),
                "captions" to
                    json(
                        "playerCaptionsTracklistRenderer" to
                            json(
                                "captionTracks" to
                                    JSONArray().put(caption(".de", "")).put(caption("a.de", "asr"))
                            )
                    ),
            )
        val streams = PlayerResponse.parse(id, data, Client.Ios).streams
        assertEquals(listOf("de.1", "de.3"), streams.audio.map { it.audioId })
        assertEquals(2, streams.audio.map { it.cacheKey }.distinct().size)
        assertEquals(listOf(".de", "a.de"), streams.subtitles.map { it.id })
        assertEquals("a.de", streams.subtitles.single { it.automatic }.id)
        assertTrue(streams.subtitles.all { it.url.endsWith("?fmt=vtt") })
    }

    @Test
    fun feedRevalidatesAndFallsBackOnServerAndParserErrors() = runBlocking {
        val channel = "UC_x5XG1OV2P6uZZ5FSM9Ttw"
        val rss =
            """<feed xmlns:yt="urn:youtube" xmlns:media="urn:media"><entry><yt:videoId>$id</yt:videoId>
            <media:group><media:statistics views="42" /></media:group>
            <title>Clip</title><published>2025-02-01T10:00:00Z</published></entry></feed>"""
        var requests = 0
        var nanos = 0L
        var fallbacks = 0
        val headers = Headers.Builder().add("ETag", "v1").add("Last-Modified", "yesterday").build()
        val feed =
            Feed(
                clock = { nanos },
                request = {
                    when (++requests) {
                        1 -> Reply(200, headers, rss)
                        2 -> {
                            assertEquals("v1", it.header("If-None-Match"))
                            assertEquals("yesterday", it.header("If-Modified-Since"))
                            Reply(304, headers, "")
                        }
                        3 -> throw HttpFailure(404)
                        4 -> throw HttpFailure(500)
                        6 -> throw RateLimitedException()
                        else -> Reply(200, headers, "<html/>")
                    }
                },
                fallback = {
                    fallbacks++
                    VideoPage(listOf(Video(id, "Fallback")))
                },
            )
        repeat(2) {
            val page = feed.updates(listOf(channel, channel)).last().page
            assertEquals("Clip", page.videos.single().title)
            assertEquals("42", page.stats[id]?.views)
            assertEquals(page, feed.updates(listOf(channel)).last().page)
            nanos += 121_000_000_000L
        }
        repeat(4) {
            val update = feed.updates(listOf(channel)).last()
            assertEquals("Fallback", update.page.videos.single().title)
            assertEquals(it == 3, update.rateLimited)
            nanos += 121_000_000_000L
        }
        assertEquals(6, requests)
        val limits = RequestLimits()
        val now = java.time.Instant.parse("2026-12-22T09:00:00Z")
        assertEquals(90L, limits.waitSeconds("90", now))
        assertEquals(60L, limits.waitSeconds(null, now))
        assertEquals(120L, limits.waitSeconds("Tue, 22 Dec 2026 09:02:00 GMT", now))
        assertEquals(3, fallbacks)
    }
}
