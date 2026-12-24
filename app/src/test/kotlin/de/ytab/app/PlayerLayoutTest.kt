package de.ytab.app

import androidx.compose.ui.unit.dp
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class PlayerLayoutTest {
    @Test
    fun portraitPlayerLeavesSpaceForDetailsAndFitsShortWindows() {
        val phone = portraitHeight(400.dp, 820.dp, landscape = false, tablet = false)
        assertTrue(phone > 400.dp && phone < 620.dp)
        assertEquals(340.dp, portraitHeight(440.dp, 340.dp, landscape = true, tablet = false))
        assertEquals(510.dp, portraitHeight(700.dp, 700.dp, landscape = true, tablet = true))
        assertEquals(320.dp, portraitHeight(180.dp, 820.dp, landscape = false, tablet = false))
    }

    @Test
    fun slowDragUsesDistanceAndQuickFlicksWorkInBothDirections() {
        fun release(mini: Boolean, movedDp: Float, velocityDp: Float, travelDp: Float = 800f): Boolean {
            val fraction = movedDp / travelDp
            val motion = PlayerMotion(if (mini) 1f - fraction else fraction)
            return motion.expandedOnRelease(mini, travelDp, velocityDp)
        }

        assertTrue(release(false, 80f, 0f))
        assertFalse(release(false, 160f, 0f))
        assertFalse(release(false, 80f, 0f, travelDp = 200f))
        assertFalse(release(true, 80f, 0f))
        assertTrue(release(true, 160f, 0f))
        assertFalse(release(false, 35f, 900f))
        assertTrue(release(true, 35f, -900f))
        assertTrue(release(false, 185f, -900f))
        assertFalse(release(true, 185f, 900f))
        assertTrue(release(false, 4f, 1400f))
        assertFalse(release(true, 4f, -1400f))
    }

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
