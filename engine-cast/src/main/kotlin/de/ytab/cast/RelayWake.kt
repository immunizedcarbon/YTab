package de.ytab.cast

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock

/** The local ExoPlayer is paused while this phone serves playback to another device. */
internal class RelayWake(context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val lock =
        power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YTab:CastRelay").apply {
            setReferenceCounted(false)
        }
    private var acquiredAt = 0L

    // Called from the controller mutex only while the receiver reports active playback.
    fun update(playing: Boolean) {
        releaseSafely {
            if (!playing || power.isInteractive) {
                if (lock.isHeld) lock.release()
                return@releaseSafely
            }
            val now = SystemClock.elapsedRealtime()
            if (!lock.isHeld || now - acquiredAt >= 15_000) {
                lock.acquire(30_000)
                acquiredAt = now
            }
        }
    }
}
