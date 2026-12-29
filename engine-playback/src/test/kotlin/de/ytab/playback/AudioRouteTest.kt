package de.ytab.playback

import android.media.AudioDeviceInfo
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AudioRouteTest {
    private var routed: Set<Int>? = setOf(1)
    private var connected = setOf(1, 2)
    private var pauses = 0
    private val route = AudioRoute({ routed }, { connected }) { pauses++ }

    @Test
    fun onlyExternalListeningOutputsAreTracked() {
        for (type in
            listOf(
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_HEARING_AID,
            )) {
            assertTrue(isListeningOutput(type, isSink = true))
            assertFalse(isListeningOutput(type, isSink = false))
        }
        assertFalse(isListeningOutput(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, isSink = true))
        assertFalse(isListeningOutput(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, isSink = true))
    }

    @Test
    fun aPendingStartKeepsItsRouteUntilPreparationEvenWithoutANoisyBroadcast() {
        route.watch(wantsPlayback = true, casting = false)
        connected = setOf(2)
        routed = emptySet()
        // State updates while waiting for the network or preparing another title.
        route.watch(wantsPlayback = true, casting = false)
        route.check()
        assertEquals(1, pauses)
        connected = setOf(1, 2)
        routed = setOf(1)
        route.check()
        connected = emptySet()
        route.check()
        assertEquals(1, pauses)
    }

    @Test
    fun removingAnUnusedDeviceOrSwitchingToAnotherHeadsetLeavesPlaybackAlone() {
        route.watch(wantsPlayback = true, casting = false)
        connected = setOf(1)
        route.check()
        connected = setOf(2)
        routed = setOf(2)
        route.check()
        assertEquals(0, pauses)
        // Even a stale routing answer cannot keep an unplugged output alive.
        connected = emptySet()
        route.check()
        assertEquals(1, pauses)
    }

    @Test
    fun aRemovalDuringRecoveryWinsOverStaleDeviceAndRouteSnapshots() {
        route.watch(wantsPlayback = true, casting = false)
        route.check(removed = setOf(2))
        assertEquals(0, pauses)
        route.check(removed = setOf(1))
        assertEquals(1, pauses)
        // Neither the reconnection nor a late preparation check re-arms playback.
        route.check()
        route.check(removed = setOf(1))
        assertEquals(1, pauses)
    }

    @Test
    fun removingTheOldRouteKeepsADifferentSelectedHeadsetPlaying() {
        route.watch(wantsPlayback = true, casting = false)
        routed = setOf(2)
        route.check(removed = setOf(1))
        assertEquals(0, pauses)
        route.check(removed = setOf(2))
        assertEquals(1, pauses)
    }

    @Test
    fun aManualSwitchToTheSpeakerWhileStillConnectedClearsTheOldRoute() {
        route.watch(wantsPlayback = true, casting = false)
        routed = emptySet()
        route.check()
        connected = emptySet()
        route.check()
        assertEquals(0, pauses)
    }

    @Test
    fun aFailedQueryPreservesTheLastKnownConnectedRoute() {
        route.watch(wantsPlayback = true, casting = false)
        routed = null
        route.check()
        assertEquals(0, pauses)
        connected = emptySet()
        route.check()
        assertEquals(1, pauses)
    }

    @Test
    fun pauseOrCastDisarmsTheLocalRequestUntilExplicitPlay() {
        route.watch(wantsPlayback = true, casting = false)
        route.watch(wantsPlayback = false, casting = false)
        connected = emptySet()
        route.check()
        connected = setOf(1)
        route.watch(wantsPlayback = true, casting = true)
        connected = emptySet()
        route.check()
        assertEquals(0, pauses)
        connected = setOf(1)
        route.watch(wantsPlayback = true, casting = false)
        connected = emptySet()
        route.check()
        assertEquals(1, pauses)
    }
}
