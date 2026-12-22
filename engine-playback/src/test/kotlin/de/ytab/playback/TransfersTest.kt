package de.ytab.playback

import de.ytab.core.Transfer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TransfersTest {
    private val job = Transfer(1, "id", "title", 140, "original", 136)

    @Test
    fun onlyIdenticalTrackSelectionsShareARow() {
        val updated = job.copy(jobId = 2, title = "updated", height = 720, bytes = 123)
        val variants =
            listOf(
                    job,
                    updated,
                    job.copy(videoItag = null),
                    job.copy(videoItag = 137),
                    job.copy(audioItag = 139),
                    job.copy(language = "dub"),
                    job.copy(videoId = "other"),
                )
                .groupBy { it.variant }
        assertEquals(6, variants.size)
        assertEquals(listOf(job, updated), variants[job.variant])
    }

    @Test
    fun downloadSelectionAndSchedulingAgreeOnEditionAndMediaType() {
        val audio =
            de.ytab.youtube.Track(
                "",
                "audio/mp4",
                "mp4a",
                128000,
                0,
                0,
                "en",
                true,
                140,
                50L,
                "a",
                "Original",
            )
        val dub = audio.copy(original = false, audioId = "dub")
        val tracks = listOf(audio, dub)
        val audioOnly = DownloadVariant("id", audio, null)
        val file = job.copy(videoItag = null, language = audio.edition)
        assertTrue(audioOnly.matches(file, tracks))
        assertFalse(audioOnly.matches(file.copy(videoItag = 136), tracks))
        assertFalse(audioOnly.matches(file.copy(videoId = "other"), tracks))
        assertFalse(audioOnly.matches(file.copy(language = dub.edition), tracks))
        val old = file.copy(language = "en")
        assertFalse(audioOnly.matches(old, tracks))
        assertTrue(audioOnly.matches(old, listOf(audio)))
    }

    @Test
    fun oldReadableFileWinsEvenWhenANewerOneIsMissingOrActive() {
        val old = job.copy(state = "done")
        val removed = old.copy(jobId = 2)
        val active = job.copy(jobId = 3, state = "running")
        val rows = listOf(removed, active, old)
        assertEquals(old, rows.preferredDownload { it == old })
        assertEquals(active, rows.preferredDownload { false })
        assertEquals(removed, listOf(removed, old).preferredDownload { false })
    }

    @Test
    fun preferRunningThenQueuedThenLargestPartialFile() {
        val running = job.copy(state = "running")
        val queued = job.copy(jobId = 2, state = "queued")
        val partial = job.copy(jobId = 3, state = "failed", bytes = 1500)
        val paused = job.copy(jobId = 4, bytes = 20)
        val rows = listOf(paused, partial, queued, running)
        assertEquals(running, rows.preferredDownload { false })
        assertEquals(queued, rows.dropLast(1).preferredDownload { false })
        assertEquals(partial, rows.take(2).preferredDownload { false })
    }

    @Test
    fun rateUsesElapsedTimeAndNewBytesOnly() {
        val resumed = TransferSample(900_000, 10_000)
        val received = TransferSample(1_200_000, 11_500)
        val stalled = TransferSample(1_200_000, 13_500)
        assertEquals(200_000L, received.rateSince(resumed))
        assertEquals(0L, stalled.rateSince(received))
        assertEquals(0L, received.rateSince(received))
        assertEquals(0L, TransferSample(0, 15_000).rateSince(stalled))
    }
}
