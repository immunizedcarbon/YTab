package de.ytab.playback

import de.ytab.core.Resume
import de.ytab.core.Video
import de.ytab.core.WatchHistory
import de.ytab.core.WatchPosition
import de.ytab.youtube.Streams
import kotlinx.coroutines.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class WatchProgressTest {
    private val video = Video("abcdefghijk", "Example", durationMs = 120_000L)
    private val playing = NowPlaying(video, local = LocalMedia.Video, started = true, playing = true)

    private class History : WatchHistory {
        val visits = mutableListOf<Long>()
        val details = mutableListOf<Video>()
        val writes = mutableListOf<Resume>()
        var gate: CompletableDeferred<Unit>? = null
        var row: WatchPosition? = null

        override suspend fun watchPosition(id: String) = row?.takeIf { it.id == id }

        override suspend fun save(video: Video, position: Long, timestamp: Long, visit: Long?) {
            gate?.await()
            if (visit != null) visits.add(visit)
            details.add(video)
            row = WatchPosition(video.id, position, video.durationMs)
            writes.add(Resume(timestamp, position))
        }

        override suspend fun savePosition(id: String, position: Long, timestamp: Long) {
            row = checkNotNull(watchPosition(id)).copy(position = position)
            writes.add(Resume(timestamp, position))
        }
    }

    @Test
    fun oneVisitAndOneMetadataWriteForTwelveTicksPauseAndBackwardSeek() = runBlocking {
        val history = History()
        val progress = WatchProgress(history, this) { 100L }
        val visit = progress.newVisit()
        visit.save(playing, true)
        for (tick in 1..12) visit.save(playing.copy(position = tick * 5000L), true)
        val paused = playing.copy(playing = false, position = 60_100)
        visit.save(paused, true)
        visit.save(paused, true)
        visit.save(paused.copy(position = 5000), true)
        assertEquals(5000L, progress.resume(video.id))
        assertEquals(1, history.visits.size)
        assertEquals(listOf(video), history.details)
        assertEquals(15, history.writes.size)
        assertTrue(history.writes.zipWithNext().all { (a, b) -> a.timestamp < b.timestamp })
        assertEquals(history.writes.last(), history.writes.reduce(Resume::join))
    }

    @Test
    fun rapidReopenWaitsForBothTheInitialInsertAndThePendingSeek() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val history = History().apply { this.gate = gate }
        val progress = WatchProgress(history, this) { 100L }
        val first = progress.newVisit()
        first.save(playing.copy(position = 9000L), true)
        first.save(playing.copy(position = 4500L), true)
        val replay = progress.newVisit()
        val resume = async { progress.resume(video.id) }
        yield()
        assertTrue(history.writes.isEmpty())
        assertFalse(resume.isCompleted)
        gate.complete(Unit)
        assertEquals(4500L, resume.await())
        replay.save(playing.copy(position = 4500L), true)
        progress.resume(video.id)
        assertEquals(2, history.visits.distinct().size)
    }

    @Test
    fun onlyStartedPlaybackWithEnabledHistoryAndAMediaSourceRecordsAVisit() = runBlocking {
        val history = History()
        val progress = WatchProgress(history, this)
        val visit = progress.newVisit()
        visit.save(playing.copy(started = false, playing = false, wantsPlayback = true), true)
        visit.save(playing.copy(local = null), true)
        visit.save(playing, false)
        assertNull(progress.resume(video.id))
        assertTrue(history.writes.isEmpty())
        visit.save(playing.copy(position = 3100L), true)
        visit.save(playing.copy(position = 6000L), false)
        assertEquals(3100L, progress.resume(video.id))
        assertEquals(1, history.writes.size)
    }

    @Test
    fun measuredDownloadDurationCanArriveAfterPlaybackStarts() = runBlocking {
        val history = History()
        val progress = WatchProgress(history, this)
        val visit = progress.newVisit()
        visit.save(playing, true)
        val measured = playing.copy(duration = 42_000L)
        visit.save(measured, true)
        visit.save(measured.copy(position = 6000L), true)
        assertEquals(6000L, progress.resume(video.id))
        assertEquals(1, history.visits.size)
        assertEquals(listOf(video, video.copy(durationMs = 42_000L)), history.details)
    }

    @Test
    fun movingLiveWindowNeverBecomesAResumePoint() = runBlocking {
        val history = History()
        val progress = WatchProgress(history, this)
        val visit = progress.newVisit()
        val streams =
            Streams(video, emptyList(), emptyList(), emptyList(), null, null, emptyList(), live = true)
        val live = playing.copy(streams = streams, local = null)
        visit.save(live.copy(position = 9000L), true)
        visit.save(live.copy(position = 25_000L), true)
        assertNull(progress.resume(video.id))
        assertEquals(0L, history.writes.single().position)
        assertEquals(1, history.visits.size)
    }

    @Test
    fun retryBeforeFirstResolutionKeepsTheOriginalStartRequest() = runBlocking {
        val history = History().apply { row = WatchPosition(video.id, 42_000, video.durationMs) }
        val progress = WatchProgress(history, this)
        val result = Streams(video, emptyList(), emptyList(), emptyList(), null, null, emptyList())
        val initial = NowPlaying(video, Phase.Resolving, wantsPlayback = true)
        val failure = Recovery().failure(ErrorKind.Network, online = true)
        val retry = initial.copy(phase = failure)
        assertEquals(42_000L, result.startPosition(retry) { progress.resume(video.id) })
        assertEquals(0L, result.startPosition(retry) { null })
        for (offset in listOf(0L, 15_000L)) {
            val explicit = initial.copy(position = offset, explicitStart = true)
            val failed = explicit.copy(phase = failure)
            assertEquals(offset, result.startPosition(failed) { error("Explicit start") })
        }
        val renewal = retry.copy(streams = result, position = 12_000)
        assertEquals(12_000L, result.startPosition(renewal) { error("Already resolved") })
    }

    @Test
    fun freshPlayerUsesStoredDurationAndRestartsInTheFinalTwoSeconds() = runBlocking {
        val history = History()
        val progress = WatchProgress(history, this)
        history.row = WatchPosition(video.id, 8000, 0)
        assertEquals(8000L, progress.resume(video.id))
        history.row = WatchPosition(video.id, 8000, 10_001)
        assertEquals(8000L, progress.resume(video.id))
        history.row = WatchPosition(video.id, 8000, 10_000)
        assertNull(progress.resume(video.id))
        history.row = WatchPosition(video.id, 0, 10_000)
        assertNull(progress.resume(video.id))
    }
}
