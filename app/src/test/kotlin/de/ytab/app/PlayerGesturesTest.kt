package de.ytab.app

import androidx.compose.ui.geometry.Offset
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlayerGesturesTest {
    private fun start(x: Float, y: Float, mini: Boolean = false) =
        playerDragStart(Offset(x, y), slop = 8f, mini = mini)

    @Test
    fun tapsAndHorizontalScrubbingRemainWithControls() {
        assertNull(start(0f, 0f))
        assertNull(start(3f, 8f))
        assertNull(start(-60f, 4f))
        assertNull(start(80f, 20f))
    }

    @Test
    fun diagonalsAndTurnsTakeOverSeekingInEitherDirection() {
        for (sign in listOf(-1f, 1f)) {
            assertNull(start(sign * 40f, 6f))
            assertEquals(12f, start(sign * 40f, 20f))
            assertEquals(32f, start(sign * 40f, 40f))
            assertEquals(92f, start(sign * 40f, 100f))
            assertEquals(-12f, start(sign * 4f, -20f))
        }
    }

    @Test
    fun miniBarClaimsBothAxesAfterTouchSlop() {
        assertNull(start(3f, -4f, mini = true))
        assertEquals(0f, start(100f, 0f, mini = true))
        assertEquals(-25.6f, requireNotNull(start(24f, -32f, mini = true)), .001f)
    }
}
