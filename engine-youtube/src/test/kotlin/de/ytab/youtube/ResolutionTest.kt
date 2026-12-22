package de.ytab.youtube

import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ResolutionTest {
    private val id = "jNQXAC9IVRw"
    private val cache = ResolutionCache()

    private fun response(): Resolution {
        val raw =
            requireNotNull(javaClass.getResourceAsStream("/youtube/player-vod.json"))
                .bufferedReader()
                .use { JSONObject(it.readText()) }
        return PlayerResponse.parse(id, raw, Client.Web)
    }

    @Test
    fun onlyOverlappingLookupsShareOneRequest() = runBlocking {
        var calls = 0
        val ready = CompletableDeferred<Unit>()
        val lookups =
            List(3) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    cache.resolve(id) {
                        calls++
                        ready.await()
                        response()
                    }
                }
            }
        ready.complete(Unit)
        val results = lookups.awaitAll()
        assertEquals(1, calls)
        assertTrue(results.all { it === results.first() })
        assertNotSame(results.first(), cache.resolve(id) { response() })
    }

    @Test
    fun cancelledPreloadDoesNotStopPlaybackAndCancelledWaiterDoesNotStopPreload() = runBlocking {
        val owner =
            launch(start = CoroutineStart.UNDISPATCHED) {
                cache.resolve(id) { awaitCancellation() }
            }
        val follower =
            launch(start = CoroutineStart.UNDISPATCHED) {
                cache.resolve(id) { error("must join") }
            }
        follower.cancelAndJoin()
        assertTrue(owner.isActive)
        val playback =
            async(start = CoroutineStart.UNDISPATCHED) {
                cache.resolve(id) { response() }
            }
        owner.cancelAndJoin()
        assertEquals(id, withTimeout(2000) { playback.await() }.video.id)
    }

    @Test
    fun failuresReachAllWaitersWithoutAmplifyingRetries() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        var attempts = 0
        val results =
            List(3) {
                async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching {
                        cache.resolve(id) {
                            attempts++
                            gate.await()
                            throw RateLimitedException()
                        }
                    }
                }
            }
        gate.complete(Unit)
        assertTrue(results.awaitAll().all { it.exceptionOrNull() is RateLimitedException })
        assertEquals(1, attempts)
        assertEquals(id, cache.resolve(id) { response() }.video.id)
    }
}
