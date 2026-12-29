package de.ytab.playback

import android.media.AudioDeviceInfo

internal fun isListeningOutput(type: Int, isSink: Boolean): Boolean =
    isSink &&
        when (type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_ACCESSORY,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST,
            AudioDeviceInfo.TYPE_HEARING_AID -> true
            else -> false
        }

/**
 * Android can omit the noisy broadcast before playback has audio focus. Remember the selected
 * media outputs across loading, retries and queue transitions. Device IDs only live in memory.
 */
internal class AudioRoute(
    private val routed: () -> Set<Int>?,
    private val connected: () -> Set<Int>,
    private val pause: () -> Unit,
) {
    private var selected: Set<Int>? = null

    fun watch(wantsPlayback: Boolean, casting: Boolean) {
        if (!wantsPlayback || casting) selected = null
        else if (selected == null) selected = routed().orEmpty()
    }

    fun check(removed: Set<Int> = emptySet()) {
        val previous = selected ?: return
        // A later output snapshot can already include a reconnected device. A confirmed
        // removal of the selected output still cancels the old request.
        val available = connected() - removed
        // A failed route query is inconclusive while the previous device is still present.
        val current = (routed() ?: previous).intersect(available)
        // A manual switch with the old output still connected is not a disconnect.
        if (previous.isNotEmpty() && previous.none(available::contains) && current.isEmpty()) {
            selected = null
            pause()
        } else selected = current
    }
}
