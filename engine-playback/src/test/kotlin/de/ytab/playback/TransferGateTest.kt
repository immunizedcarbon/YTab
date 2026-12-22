package de.ytab.playback

import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TransferGateTest {
    @Test
    fun resumingWaitsForFileCleanupButOtherDownloadsCanRun() = runBlocking {
        val gate = TransferGate()
        val closing = CompletableDeferred<Unit>()
        val first =
            launch(start = CoroutineStart.UNDISPATCHED) {
                gate.run(1) {
                    try {
                        awaitCancellation()
                    } finally {
                        nonCancellable { closing.await() }
                    }
                }
            }
        first.cancel()
        val resumed = async(start = CoroutineStart.UNDISPATCHED) { gate.run(1) {} }
        gate.run(2) { assertFalse(resumed.isCompleted) }
        closing.complete(Unit)
        withTimeout(2000) { resumed.await() }
    }
}
