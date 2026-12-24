package de.ytab.playback

import de.ytab.core.Options
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class TempoPreviewTest {
    @Test
    fun cancelRestoresLatestPreferencesAndKeepsUnrelatedChanges() {
        val state = PlaybackOptions()
        val saved = Options(pitch = .95f)
        assertEquals(saved, state.update(saved))
        val preview = TempoPreview(1.25f, .8f)
        assertEquals(saved.copy(speed = 1.25f, pitch = .8f), state.listen(preview))
        val imported = Options(speed = 1.1f, skipSilence = true)
        assertEquals(imported.copy(speed = 1.25f, pitch = .8f), state.update(imported))
        assertEquals(imported, state.finish(preview, committed = false))
    }

    @Test
    fun applyingOrClosingAnOlderDialogCannotUndoTheNewerPreview() {
        val state = PlaybackOptions()
        val old = TempoPreview(1.25f, .9f)
        val active = TempoPreview(1.25f, .9f)
        state.listen(old)
        val expected = state.listen(active)
        assertNull(state.finish(old, committed = false))
        assertEquals(expected, state.finish(active, committed = true))
        val reset = TempoPreview(1f, 1f)
        assertEquals(Options(), state.listen(reset))
        assertEquals(expected, state.finish(reset, committed = false))
    }
}
