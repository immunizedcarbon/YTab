package de.ytab.playback

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlaybackNetworkTest {
    private val updates = mutableListOf<String?>()
    private val access = PlaybackNetwork<Int, String> { updates.add(it) }

    @Test
    fun aNewDefaultWaitsForAppAccessAndIgnoresThePreviousNetwork() {
        access.available(1)
        access.capabilities(1, "wifi", suspended = false)
        access.blocked(1, false)
        assertEquals("wifi", updates.last())

        access.available(2)
        access.capabilities(2, "mobile", suspended = false)
        access.blocked(2, true)
        access.capabilities(2, "mobile updated", suspended = false)
        access.blocked(1, false)
        access.capabilities(1, "wifi", suspended = false)
        assertNull(updates.last())
        assertEquals(listOf("wifi"), updates.filterNotNull())

        access.blocked(2, false)
        access.lost(1)
        assertEquals("mobile updated", updates.last())
        access.lost(2)
        access.blocked(2, false)
        assertNull(updates.last())
    }

    @Test
    fun signalAndAppAccessMustBothReturnOnTheSameNetwork() {
        access.available(1)
        access.capabilities(1, "mobile", suspended = true)
        access.blocked(1, false)
        assertNull(updates.last())

        access.capabilities(1, "mobile", suspended = false)
        assertEquals("mobile", updates.last())
        access.capabilities(1, "mobile", suspended = true)
        assertNull(updates.last())
        access.blocked(1, true)
        access.capabilities(1, "mobile", suspended = false)
        assertNull(updates.last())
        access.blocked(1, false)
        assertEquals("mobile", updates.last())
        assertEquals(listOf("mobile", "mobile"), updates.filterNotNull())
    }

    @Test
    fun losingAccessDuringBackoffPreservesTheCurrentPositionAndLatestIntent() {
        val budget = Recovery()
        val retry = budget.failure(ErrorKind.Network, online = true)
        val request = NowPlaying(phase = retry, position = 58_000, wantsPlayback = true)
        assertSame(request, request.afterRetryDelay(online = true))
        for (intent in listOf(true, false)) {
            val latest = request.copy(wantsPlayback = intent)
            assertEquals(
                latest.copy(phase = Phase.WaitingForNetwork),
                latest.afterRetryDelay(online = false),
            )
        }
        assertEquals(1, budget.attempts)
        val manual = request.copy(phase = Phase.Resolving)
        assertSame(manual, manual.afterRetryDelay(online = false))
    }
}
