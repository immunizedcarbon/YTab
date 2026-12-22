package de.ytab.app

import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlayerLayoutTest {
    @Test
    fun navigationAndSideInsetsAreOnlyCountedOnce() {
        // A 100px corner with a 40px navigation bar leaves a 60/80/100 triangle.
        assertEquals(20, cornerInsetPx(radius = 100, dx = 100, dy = 60))
        assertEquals(8, cornerInsetPx(radius = 100, dx = 88, dy = 60))
        assertEquals(0, cornerInsetPx(radius = 100, dx = 80, dy = 60))
        assertEquals(0, cornerInsetPx(radius = 100, dx = 70, dy = 60))
    }

    @Test
    fun noInsetForSquareEdgesOrWhenTheBarClearsTheCorner() {
        assertEquals(0, cornerInsetPx(0, 0, 0))
        assertEquals(0, cornerInsetPx(80, 80, 0))
        assertEquals(0, cornerInsetPx(80, 80, -1))
        assertEquals(0, cornerInsetPx(80, -1, 80))
    }

    @Test
    fun anExposedCornerRoundsToTheFirstSafePixel() {
        for (dy in 1..100) {
            val inset = cornerInsetPx(100, 100, dy)
            val x = 100 - inset
            assertTrue(x * x + dy * dy <= 10000)
            assertTrue((x + 1) * (x + 1) + dy * dy > 10000)
        }
    }

    @Test
    fun statusBarAndControlsFadeWhileDragging() {
        val motion = PlayerMotion(.04f)
        assertEquals(.5f, motion.controlsAlpha, .0001f)
        assertTrue(motion.showControls)
        motion.progress = .13f
        assertEquals(.5f, motion.headerShade, .0001f)
        assertFalse(motion.showControls)
        motion.progress = 1f
        assertEquals(0f, motion.headerShade)
        assertEquals(1f, motion.barAlpha)
    }

    @Test
    fun dragAndCancelKeepTheTwoPagesLegible() {
        val motion = PlayerMotion(0f)
        for (i in (0..100) + (100 downTo 0)) {
            motion.progress = i / 100f
            if (motion.detailsAlpha > 0f) {
                assertEquals(1f, motion.sheetAlpha)
                assertFalse(motion.compact)
            }
            if (motion.barAlpha > 0f) {
                assertEquals(0f, motion.sheetAlpha)
                assertTrue(motion.compact)
            }
            if (motion.showControls) assertFalse(motion.compact)
        }
        assertEquals(1f, motion.headerShade)
        assertEquals(1f, motion.detailsAlpha)
    }

    @Test
    fun thumbnailAndControlsHaveSpaceBeyondThePhysicalCorner() {
        val pixel = MiniPlayerInsets(5.dp, 5.dp)
        assertEquals(12.dp, pixel.thumbnailStart)
        assertEquals(9.dp, pixel.controlsEnd)
        val asymmetric = MiniPlayerInsets(34.dp, 0.dp)
        assertEquals(40.dp, asymmetric.thumbnailStart)
        assertEquals(6.dp, asymmetric.controlsEnd)
    }
}
