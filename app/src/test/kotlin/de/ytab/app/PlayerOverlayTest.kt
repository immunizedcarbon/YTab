package de.ytab.app

import androidx.compose.runtime.mutableStateOf
import de.ytab.core.Video
import de.ytab.playback.NowPlaying
import de.ytab.playback.Phase
import de.ytab.playback.SubtitleChoice
import de.ytab.youtube.Streams
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlayerOverlayTest {
    @Test
    fun automaticCaptionNotesDoNotRepeatTheProviderLabel() {
        val track = SubtitleChoice("asr", "en", "", automatic = true, selected = false)
        for (name in
            listOf(
                "English (auto-generated)",
                "English (Auto‑Generated)",
                "Deutsch (automatisch erstellt)",
                "Español (generados automáticamente)",
                "Français (générés automatiquement)",
            )
        ) assertFalse(track.needsAutomaticNote(name), name)
        assertTrue(track.needsAutomaticNote("English"))
        assertFalse(track.copy(automatic = false).needsAutomaticNote("English"))
    }

    @Test
    fun draggingKeepsThePreviewTimeUntilTheFingerIsReleased() {
        val state =
            mutableStateOf(NowPlaying(phase = Phase.Playing, duration = 80000, position = 1600))
        val overlay = PlayerOverlay(state, remote = false)
        assertTrue(overlay.canSeek)
        assertEquals(1L, overlay.elapsedSeconds)
        overlay.seeking = 17300
        state.value = state.value.copy(position = 2300)
        assertTrue(overlay.scrubbing)
        assertEquals(17L, overlay.elapsedSeconds)
        overlay.seeking = null
        assertFalse(overlay.scrubbing)
        assertEquals(2L, overlay.elapsedSeconds)
        state.value = state.value.copy(phase = Phase.WaitingForNetwork)
        assertFalse(overlay.canSeek)
    }

    @Test
    fun localDvrCountsBackFromTheEdgeWhileCastRemainsLive() {
        val streams =
            Streams(
                Video("v", "Test"),
                emptyList(),
                emptyList(),
                emptyList(),
                null,
                null,
                emptyList(),
                live = true,
            )
        val state =
            mutableStateOf(NowPlaying(phase = Phase.Playing, streams = streams, duration = 60000))
        val local = PlayerOverlay(state, remote = false)
        val remote = PlayerOverlay(state, remote = true)
        assertFalse(local.canSeek)
        assertEquals(0L, local.elapsedSeconds)
        state.value = state.value.copy(dvr = true, liveOffsetMs = 5400, atLiveEdge = false)
        assertTrue(local.canSeek)
        assertFalse(remote.canSeek)
        assertEquals(5L, local.elapsedSeconds)
        local.seeking = 12000
        assertEquals(48L, local.elapsedSeconds)
        local.seeking = null
        state.value = state.value.copy(atLiveEdge = true)
        assertEquals(0L, local.elapsedSeconds)
    }
}
