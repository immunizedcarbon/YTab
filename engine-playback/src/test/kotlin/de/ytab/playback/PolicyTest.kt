package de.ytab.playback

import android.net.NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
import android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
import android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED
import de.ytab.core.Options
import de.ytab.core.Video
import de.ytab.youtube.AccessReason
import de.ytab.youtube.FormatChangedException
import de.ytab.youtube.RateLimitedException
import de.ytab.youtube.SabrStalledException
import de.ytab.youtube.VideoAccessException
import de.ytab.youtube.VideoUnavailableException
import java.io.IOException
import java.net.UnknownHostException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PolicyTest {
    @Test
    fun exhaustedSeeksReturnToThePlayerWithoutRepeatingTheLoaderBudget() {
        val stalled = SabrStalledException()
        val wrapped = IOException(stalled)
        assertEquals(ErrorKind.Source, stalled.mediaSourceError())
        assertEquals(ErrorKind.Source, wrapped.mediaSourceError())
        assertNull(wrapped.terminalMediaError())
        val recovery = Recovery()
        for (attempt in 1..3)
            assertEquals(
                Phase.Recovering(ErrorKind.Source, attempt),
                recovery.failure(wrapped.mediaSourceError()!!, online = true),
            )
        assertEquals(Phase.Failed(ErrorKind.Source), recovery.failure(ErrorKind.Source, true))
        assertEquals(ErrorKind.Expired, IOException(FormatChangedException()).mediaSourceError())
        assertEquals(ErrorKind.Source, IOException(UnsupportedLiveWindow()).mediaSourceError())
        assertEquals(ErrorKind.RateLimit, IOException(RateLimitedException()).mediaSourceError())
        assertNull(IOException(stalled.message).mediaSourceError())
        assertNull(UnknownHostException().mediaSourceError())
    }

    @Test
    fun providerRefusalsAndThrottlingStopLoaderRetries() {
        assertEquals(
            ErrorKind.Unavailable,
            IOException(VideoUnavailableException()).terminalMediaError(),
        )
        assertEquals(ErrorKind.RateLimit, IOException(RateLimitedException()).terminalMediaError())
        for (access in AccessReason.entries) {
            val reason = ErrorKind.Restricted(access)
            assertEquals(reason, IOException(VideoAccessException(access)).terminalMediaError())
            val budget = Recovery()
            for (online in listOf(true, false)) {
                val failure = budget.failure(reason, online)
                assertEquals(Phase.Failed(reason), failure)
                assertTrue(failure.restricted)
                assertEquals(
                    access in
                        setOf(
                            AccessReason.LiveOffline,
                            AccessReason.Upcoming,
                            AccessReason.NotPlayable,
                        ),
                    reason.manualRetry,
                )
                assertEquals(0, budget.attempts)
            }
        }
        assertNull(IOException("Video unavailable").terminalMediaError())
        assertNull(UnknownHostException().terminalMediaError())
    }

    @Test
    fun coverSurvivesPausedPreparationAndDisappearsAfterPlay() {
        val prepared = NowPlaying(phase = Phase.Paused, renderedFrame = true, position = 30_000)
        assertTrue(prepared.showCover)
        assertTrue(prepared.copy(wantsPlayback = true).showCover)
        val playing = prepared.withPlayback(true)
        assertFalse(playing.showCover)
        assertFalse(playing.withPlayback(false).showCover)
        assertTrue(playing.copy(audioOnly = true).showCover)
    }

    @Test
    fun autoplayWaitsForTheFirstVideoFrame() {
        val playing = NowPlaying(wantsPlayback = true).withPlayback(true)
        assertTrue(playing.showCover)
        assertFalse(playing.copy(renderedFrame = true).showCover)
    }

    @Test
    fun silenceSkippingRequiresBothTheSettingAndAudioMode() {
        val enabled = Options(skipSilence = true)
        val video = NowPlaying()
        val audio = video.copy(audioOnly = true)
        assertFalse(video.skipSilence(enabled))
        assertFalse(audio.skipSilence(Options()))
        assertTrue(audio.skipSilence(enabled))
    }

    @Test
    fun audioOffloadFollowsTheCurrentTrackOnly() {
        val normal = Options()
        val audio = NowPlaying(audioOnly = true)
        val queued = audio.copy(queue = listOf(Video("abcdefghijk", "Next")))
        assertTrue(audio.allowAudioOffload(normal))
        assertTrue(queued.allowAudioOffload(normal))
        for (status in QueueLoad.entries) {
            assertTrue(audio.copy(queueLoad = status).allowAudioOffload(normal))
            assertTrue(queued.copy(queueLoad = status).allowAudioOffload(normal))
        }
        assertFalse(queued.copy(audioOnly = false).allowAudioOffload(normal))
        assertFalse(queued.copy(speedHeld = true).allowAudioOffload(normal))
        assertFalse(queued.allowAudioOffload(normal.copy(skipSilence = true)))
        assertFalse(queued.allowAudioOffload(normal.copy(speed = 1.25f)))
        assertFalse(queued.allowAudioOffload(normal.copy(pitch = .9f)))
    }

    @Test
    fun unavailableVideosDoNotSpendRetriesOrWaitForTheNetwork() {
        val recovery = Recovery()
        for (online in listOf(true, false)) assertEquals(
            Phase.Failed(ErrorKind.Unavailable),
            recovery.failure(ErrorKind.Unavailable, online),
        )
        assertEquals(0, recovery.attempts)
    }

    @Test
    fun seekCannotMaskFailuresOrRecovery() {
        assertFalse(Phase.WaitingForNetwork.allowsSeeking)
        assertFalse(Phase.Failed(ErrorKind.RateLimit).allowsSeeking)
        assertFalse(Phase.Recovering(ErrorKind.Expired, 1).allowsSeeking)
        assertTrue(Phase.Paused.allowsSeeking)
        assertTrue(Phase.Ended.allowsSeeking)
    }

    @Test
    fun bolaFavorsLowRatesNearEmptyBuffer() {
        val rates = listOf(100, 300, 800)
        assertEquals(100, Bola.select(rates, 0.0, 30.0, 1000))
        assertEquals(800, Bola.select(rates, 30.0, 30.0, 1000))
    }

    @Test
    fun bolaRespectsBudgetEvenWhenFull() {
        assertEquals(300, Bola.select(listOf(100, 300, 800), 40.0, 30.0, 500))
        assertEquals(100, Bola.select(listOf(100, 300, 800), 40.0, 30.0, 20))
    }

    @Test
    fun kalmanAndSchmittSuppressOscillations() {
        val filter = Throughput()
        val rate = BitrateBps(1000)
        repeat(4) { filter.sample(300, rate) }
        assertTrue(filter.constrained)
        listOf(1050L, 900, 1080, 1100, 1000).forEach { filter.sample(it, rate) }
        assertTrue(filter.constrained)
        repeat(4) { filter.sample(2200, rate) }
        assertFalse(filter.constrained)
        repeat(3) { filter.sample(0, rate) }
        assertTrue(filter.constrained)
    }

    @Test
    fun fifoReclaimsBytesAndHandlesOversizeItems() {
        val fifo = S3Fifo<String>(10)
        fifo.add("a", 8)
        assertEquals(listOf("a"), fifo.add("b", 5))
        assertEquals(5L, fifo.size)
        assertTrue("long" in fifo.add("long", 11))
        assertTrue(fifo.size <= 10)
    }

    @Test
    fun repeatedSpansSurviveOneTimeScan() {
        val fifo = S3Fifo<Int>(100)
        fifo.add(0, 10)
        repeat(2) { fifo.touch(0) }
        val victims = (1..80).flatMap { fifo.add(it, 10) }
        assertFalse(0 in victims)
        assertEquals(100L, fifo.size)
        assertEquals(81 - fifo.size.toInt() / 10, victims.size)
    }

    @Test
    fun ghostHitPromotesARevisitedItem() {
        val fifo = S3Fifo<Int>(50)
        for (i in 0..5) fifo.add(i, 10)
        fifo.add(0, 10)
        assertFalse(0 in (6..20).flatMap { fifo.add(it, 10) })
    }

    @Test
    fun onlySustainedLivePlaybackRestoresAutomaticRetries() {
        val recovery = Recovery(1)
        val first = Phase.Recovering(ErrorKind.Network, 1)
        assertEquals(first, recovery.failure(ErrorKind.Network, true))
        repeat(2) { recovery.onProgress(live = true, consecutiveSeconds = 59) }
        recovery.onProgress(live = false, consecutiveSeconds = 60)
        assertEquals(Phase.Failed(ErrorKind.Network), recovery.failure(ErrorKind.Network, true))
        recovery.onProgress(live = true, consecutiveSeconds = 60)
        assertEquals(first, recovery.failure(ErrorKind.Network, true))
        assertEquals(Phase.Failed(ErrorKind.Network), recovery.failure(ErrorKind.Network, true))
    }

    @Test
    fun retryWaitsForPortalLoginButDoesNotRequireValidationProbes() {
        fun online(vararg capabilities: Int) = canRetryPlayback(capabilities::contains)
        assertFalse(online())
        assertFalse(online(NET_CAPABILITY_INTERNET, NET_CAPABILITY_CAPTIVE_PORTAL))
        assertTrue(online(NET_CAPABILITY_INTERNET))
        assertTrue(online(NET_CAPABILITY_INTERNET, NET_CAPABILITY_VALIDATED))
    }

    @Test
    fun offlineWaitDoesNotSpendTheRecoveryBudget() {
        val recovery = Recovery(1)
        assertEquals(Phase.WaitingForNetwork, recovery.failure(ErrorKind.Network, false))
        assertEquals(
            Phase.Recovering(ErrorKind.Expired, 1),
            recovery.failure(ErrorKind.Expired, true),
        )
        assertEquals(Phase.Failed(ErrorKind.Network), recovery.failure(ErrorKind.Network, true))
    }

    @Test
    fun failedDecoderCannotRestartForever() {
        val recovery = Recovery()
        repeat(3) { assertTrue(recovery.failure(ErrorKind.Decoder, true) is Phase.Recovering) }
        assertTrue(recovery.failure(ErrorKind.Decoder, true) is Phase.Failed)
        recovery.reset()
        assertEquals(
            Phase.Recovering(ErrorKind.Source, 1),
            recovery.failure(ErrorKind.Source, true),
        )
    }
}
