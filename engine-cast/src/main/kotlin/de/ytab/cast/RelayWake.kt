package de.ytab.cast

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock

internal enum class RelayWakeAction {
    Release,
    Keep,
    Renew,
}

internal val Remote.wakeAction: RelayWakeAction
    get() =
        when {
            finished || !connected() -> RelayWakeAction.Release
            playing() == true -> RelayWakeAction.Renew
            this is GoogleCast && buffering -> RelayWakeAction.Keep
            else -> RelayWakeAction.Release
        }

/** The local ExoPlayer is paused while this phone serves playback to another device. */
internal class RelayWake(context: Context) {
    private val power = context.getSystemService(PowerManager::class.java)
    private val lock =
        power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "YTab:CastRelay").apply {
            setReferenceCounted(false)
        }
    private var acquiredAt = 0L

    // Called only under the controller mutex.
    fun update(action: RelayWakeAction) {
        releaseSafely {
            if (action == RelayWakeAction.Release || power.isInteractive) {
                if (lock.isHeld) lock.release()
                return@releaseSafely
            }
            // Buffering may use the remaining timeout, but cannot start or extend it.
            if (action == RelayWakeAction.Keep) return@releaseSafely
            val now = SystemClock.elapsedRealtime()
            if (!lock.isHeld || now - acquiredAt >= 15_000) {
                lock.acquire(30_000)
                acquiredAt = now
            }
        }
    }
}
