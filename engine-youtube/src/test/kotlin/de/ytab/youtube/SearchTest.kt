package de.ytab.youtube

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SearchTest {
    private val requests = mutableListOf<Request>()
    private var reply = "{}"
    private val http =
        Transport(
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    requests.add(request)
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(reply.toResponseBody())
                        .build()
                }
                .build()
        )

    @Test
    fun suggestionsEncodeInputAndKeepOnlyDistinctTextInOrder() = runBlocking {
        assertTrue(http.suggestions(" ").isEmpty())
        assertTrue(http.suggestions("x".repeat(257)).isEmpty())
        assertTrue(requests.isEmpty())
        reply = """["test",["One"," one ",null,1,"",{},["x"],"two","a\nb"]]"""
        assertEquals(listOf("One", "two"), http.suggestions("  Ä & +#?  "))
        val url = requests.single().url
        assertEquals("yt", url.queryParameter("ds"))
        assertEquals("Ä & +#?", url.queryParameter("q"))
        reply = JSONArray().put("test").put(JSONArray((1..20).map { "a$it" })).toString()
        assertEquals(10, http.suggestions("a").size)
        reply = "<html>"
        assertTrue(http.suggestions("a").isEmpty())
        reply = "x".repeat(33 * 1024)
        assertTrue(http.suggestions("a").isEmpty())
        assertEquals(4, requests.size)
    }

    @Test
    fun cancellingSuggestionsCancelsTheCall() = runBlocking {
        val started = CompletableDeferred<Call>()
        val release = CountDownLatch(1)
        val client =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    started.complete(chain.call())
                    release.await(5, TimeUnit.SECONDS)
                    throw java.io.IOException()
                }
                .build()
        val job = launch { Transport(client).suggestions("test") }
        try {
            val call = withTimeout(5_000) { started.await() }
            job.cancelAndJoin()
            assertTrue(call.isCanceled())
        } finally {
            release.countDown()
        }
    }

    private fun lastBody(): JSONObject {
        val buffer = Buffer()
        requests.last().body!!.writeTo(buffer)
        return JSONObject(buffer.readUtf8())
    }

    @Test
    fun durationIsSentOnlyForInitialFilteredSearch() = runBlocking {
        val catalog = Catalog(InnerTube(http))
        catalog.search("  test ", SearchDuration.ANY)
        assertFalse(lastBody().has("params"))
        assertEquals("test", lastBody().getString("query"))
        val command = json("continuationCommand" to json("token" to "next"))
        val item = json("continuationEndpoint" to command)
        reply = json("contents" to json("continuationItemRenderer" to item)).toString()
        for ((duration, params) in
            listOf(
                SearchDuration.SHORT to "EgIYBA%3D%3D",
                SearchDuration.MEDIUM to "EgIYBQ%3D%3D",
                SearchDuration.LONG to "EgIYAg%3D%3D",
            )
        ) {
            val page = catalog.search("test", duration)
            assertEquals(params, lastBody().getString("params"))
            catalog.more(requireNotNull(page.next))
            assertEquals("/youtubei/v1/search", requests.last().url.encodedPath)
            assertEquals("next", lastBody().getString("continuation"))
            assertFalse(lastBody().has("params"))
            assertFalse(lastBody().has("query"))
        }
    }

    @Test
    fun approximatePublicationAgeIsOnlyAvailableForKnownPastLabels() {
        fun age(label: String) = VideoStats("", label).publicationAgeSeconds

        assertEquals(120L, age("Vor 2 Minuten gestreamt"))
        assertEquals(3_600L, age("Premiered 1 hour ago"))
        assertEquals(86_400L, age("il y a 1\u00a0jour"))
        assertEquals(14 * 86_400L, age("hace 2 semanas"))
        assertEquals(8 * 30 * 86_400L, age("8 месяцев назад"))
        assertEquals(365 * 86_400L, age("hace 1 año"))
        assertEquals(5L, age("5 seconds ago"))
        assertNull(age("in 2 days"))
        assertNull(age("10 views"))
        assertNull(age(""))
        assertNull(VideoStats("", "1 day ago", live = true).publicationAgeSeconds)
        assertNull(VideoStats("", "1 day ago", scheduledMs = 10L).publicationAgeSeconds)
    }
}
