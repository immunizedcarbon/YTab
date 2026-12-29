package de.ytab.cast

import java.io.ByteArrayOutputStream
import java.io.IOException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol as HttpProtocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RelayTest {
    private val client = OkHttpClient.Builder().followRedirects(false).build()

    private fun relay(respond: (Request) -> Response): HlsRelay {
        val fake = client.newBuilder().addInterceptor { respond(it.request()) }.build()
        return HlsRelay("http://receiver.test", "/live", fake)
    }

    private fun Request.reply(code: Int, body: String = "", location: String? = null) =
        Response.Builder()
            .request(this)
            .protocol(HttpProtocol.HTTP_1_1)
            .code(code)
            .message("test")
            .apply { if (location != null) header("Location", location) }
            .body(body.toResponseBody())
            .build()

    @Test
    fun liveRedirectsKeepRangesAndResolveSegmentsAgainstTheFinalPlaylist() {
        val requests = mutableListOf<Request>()
        val relay = relay { request ->
            requests += request
            when (request.url.encodedPath) {
                "/main" -> request.reply(302, location = "https://cdn.googlevideo.com/dir/index")
                "/dir/index" -> request.reply(200, "#EXTM3U\n#EXTINF:2,\npart.ts")
                "/dir/part.ts" -> request.reply(307, location = "/edge/part.ts")
                else -> request.reply(206, "segment")
            }
        }
        val url = relay.register("https://example.googlevideo.com/main".toHttpUrl())
        val out = ByteArrayOutputStream()
        relay.serve(url.toHttpUrl().encodedPath, "GET", null, "", out)
        val part = out.toString(Charsets.UTF_8).lineSequence().last().toHttpUrl()
        assertEquals("receiver.test", part.host)
        out.reset()
        relay.serve(part.encodedPath, "GET", RelayRange.parse("bytes=7-13"), "", out)
        assertTrue(out.toString(Charsets.UTF_8).endsWith("\r\n\r\nsegment"))
        assertEquals(listOf("/main", "/dir/index", "/dir/part.ts", "/edge/part.ts"),
            requests.map { it.url.encodedPath })
        assertEquals(listOf(null, null, "bytes=7-13", "bytes=7-13"), requests.map { it.header("Range") })
        assertTrue(requests.drop(1).all { it.url.host == "cdn.googlevideo.com" })
    }

    @Test
    fun redirectTargetsAreCheckedBeforeTheNextRequestAndCyclesAreBounded() {
        for (next in listOf("http://cdn.googlevideo.com/x", "https://cdn.googlevideo.com:8443/x",
            "//cdn.googlevideo.com.example.org/x", "//user@cdn.googlevideo.com/x", "//127.0.0.1/x",
            "/main", null)) {
            var calls = 0
            val relay = relay { request -> calls++; request.reply(302, location = next) }
            val path = relay.register("https://example.googlevideo.com/main".toHttpUrl()).toHttpUrl()
            assertThrows(IOException::class.java) {
                relay.serve(path.encodedPath, "GET", null, "", ByteArrayOutputStream())
            }
            assertEquals(1, calls)
        }
        var calls = 0
        val relay = relay { request -> request.reply(302, location = "/part" + ++calls) }
        val path = relay.register("https://example.googlevideo.com/main".toHttpUrl()).toHttpUrl()
        assertThrows(IOException::class.java) {
            relay.serve(path.encodedPath, "GET", null, "", ByteArrayOutputStream())
        }
        assertEquals(5, calls)
    }

    @Test
    fun extensionlessPlaylistsUseLocalUrlsAndLocalByteOffsets() {
        val base = "http://192.168.10.12:10000"
        val origin = "https://example.googlevideo.com/master".toHttpUrl()
        val relay = HlsRelay(base, "/session/live", client)
        assertTrue(relay.register(origin).endsWith(".m3u8"))
        val master =
            relay.rewrite(
                """
                #EXTM3U
                # Origin $origin
                #EXT-X-SESSION-DATA:DATA-ID="title",VALUE="Example"
                #EXT-X-MEDIA:TYPE=AUDIO,URI="sound?track=2"
                #EXT-X-STREAM-INF:BANDWIDTH=400000
                video?track=3
                """
                    .trimIndent(),
                origin,
            )
        val text = master.decodeToString()
        assertFalse(text.contains("googlevideo"))
        assertFalse(text.contains("Example"))
        assertFalse(text.contains("track="))
        assertTrue(text.contains("URI=\"$base/session/live/2.m3u8\""))
        assertTrue(text.endsWith("$base/session/live/3.m3u8"))
        assertEquals(
            "#EXTM3U\n#EXTINF:3,\n$base/session/live/4.ts",
            relay.rewrite("#EXTM3U\n#EXTINF:3,Example\npart.ts", origin).decodeToString(),
        )
        val out = ByteArrayOutputStream()
        out.serveBytes(
            "GET",
            "",
            RelayRange.parse("bytes=-6"),
            master.size.toLong(),
            HlsRelay.MIME,
        ) { start, length ->
            out.write(master, start.toInt(), length.toInt())
        }
        val reply = out.toString(Charsets.UTF_8)
        val offsets = "${master.size - 6}-${master.lastIndex}/${master.size}"
        assertTrue(reply.contains("Content-Range: bytes $offsets"))
        assertEquals("3.m3u8", reply.substringAfter("\r\n\r\n"))
    }

    @Test
    fun castKeepsAdaptiveVariantsWithinTheReceiverProfile() {
        val origin = "https://example.googlevideo.com/master".toHttpUrl()
        val base = "http://example.test"
        val master =
            """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=400000,CODECS="mp4a.40.5,avc1.42C015",RESOLUTION=426x240
            low
            #EXT-X-STREAM-INF:BANDWIDTH=8000000,CODECS="avc1.64002A,mp4a.40.2",RESOLUTION=1920x1080,FRAME-RATE=59.940
            # variant comment
            high
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,CODECS="avc1.640029,mp4a.40.2",RESOLUTION=1920x1080,FRAME-RATE=50
            exceedsFrameRate
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,CODECS="avc1.64002A,mp4a.40.2",RESOLUTION=1920x1080,FRAME-RATE=30
            exceedsLevel
            #EXT-X-STREAM-INF:BANDWIDTH=4000000,CODECS="avc1.4D4020,mp4a.40.2",RESOLUTION=1280x720,FRAME-RATE=60
            medium
            """
                .trimIndent()
        val cast = HlsRelay(base, "/live", client, legacyCast = true)
        val filtered = cast.rewrite(master, origin).decodeToString()
        assertTrue(filtered.contains("426x240"))
        assertTrue(filtered.contains("1280x720"))
        assertFalse(filtered.contains("1920x1080"))
        assertEquals(
            listOf("$base/live/1.m3u8", "$base/live/2.m3u8"),
            filtered.lines().filterNot { it.startsWith('#') },
        )
        val other = HlsRelay(base, "/live", client).rewrite(master, origin).decodeToString()
        assertTrue(other.contains("1920x1080"))
        val unknown = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=700000\nvideo"
        assertTrue(cast.rewrite(unknown, origin).decodeToString().contains("BANDWIDTH=700000"))
    }

    @Test
    fun transportStreamDetectionPreservesBytesAndExplicitMimeTypes() {
        val packets = ByteArray(3 * 188) { if (it % 188 == 0) 0x47 else 0 }
        val source = Buffer().write(packets)
        val generic = "application/octet-stream"
        assertEquals("video/mp2t", HlsRelay.segmentMime(generic, source))
        assertEquals("video/mp4", HlsRelay.segmentMime("video/mp4", source))
        assertArrayEquals(packets, source.readByteArray())
        assertEquals(generic, HlsRelay.segmentMime(generic, Buffer().write(packets, 0, 376)))
        packets[188] = 0
        assertEquals(generic, HlsRelay.segmentMime(generic, Buffer().write(packets)))
    }

    @Test
    fun rangesAreSingleBoundedAndHeadHasNoBody() {
        assertEquals(2L..5L, RelayRange.parse("bytes=2-")?.resolve(6))
        assertEquals(0L..5L, RelayRange.parse("bytes=-12")?.resolve(6))
        assertEquals(0L..5L, RelayRange.parse("bytes=0-8")?.resolve(6))
        assertEquals("bytes=2-4", RelayRange.parse("BYTES=02-4")?.header)
        for (invalid in listOf("bytes=-", "bytes=-0", "bytes=3-2", "bytes=0-1,4-5")) {
            assertNull(RelayRange.parse(invalid))
        }
        val out = ByteArrayOutputStream()
        out.serveBytes("HEAD", "", RelayRange.parse("bytes=0-1"), 6, "video/mp4") { _, _ ->
            error("Unexpected response body")
        }
        assertTrue(out.toString().endsWith("Content-Length: 2\r\n\r\n"))
        out.reset()
        out.serveBytes("GET", "", RelayRange.parse("bytes=6-"), 6, "video/mp4") { _, _ ->
            error("Unexpected response body")
        }
        assertTrue(out.toString().startsWith("HTTP/1.1 416"))
        assertTrue(out.toString().contains("Content-Range: bytes */6"))
    }
}
