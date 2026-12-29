package de.ytab.playback

import de.ytab.youtube.AccessReason
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class QueuePlayerTest {
    @Test
    fun anExistingSessionKeepsTheRequestUntilMedia3HasTheNewSource() {
        val recovery = Recovery()
        val retry = recovery.failure(ErrorKind.Network, online = true)
        val offline = recovery.failure(ErrorKind.Network, online = false)
        assertTrue(retry.holdSession(replacing = false))
        assertTrue(offline.holdSession(replacing = false))
        for (phase in listOf(retry, offline, Phase.Resolving, Phase.Preparing)) {
            assertTrue(phase.holdSession(replacing = true))
            assertEquals(PendingCommand.Pause, phase.pendingCommand(play = false))
            assertEquals(PendingCommand.PlayWhenReady, phase.pendingCommand(play = true))
        }
        for (phase in listOf(Phase.Resolving, Phase.Preparing))
            assertFalse(phase.holdSession(replacing = false))
        for (phase in
            listOf(
                Phase.Buffering,
                Phase.Playing,
                Phase.Paused,
                Phase.Seeking,
                Phase.Ended,
                Phase.Idle,
            )) assertFalse(phase.holdSession(replacing = true))
    }

    @Test
    fun androidPlayUsesTheSameRetryRulesAsTheAppAfterFailure() {
        for (reason in
            listOf(
                ErrorKind.Unavailable,
                ErrorKind.RateLimit,
                ErrorKind.Network,
                ErrorKind.Expired,
                ErrorKind.Source,
            ) + AccessReason.entries.map { ErrorKind.Restricted(it) }) {
            val phase = Phase.Failed(reason)
            assertTrue(phase.holdSession(replacing = false))
            assertEquals(PendingCommand.Pause, phase.pendingCommand(play = false))
            assertEquals(
                if (reason.manualRetry) PendingCommand.Retry else null,
                phase.pendingCommand(play = true),
            )
        }
    }
}
