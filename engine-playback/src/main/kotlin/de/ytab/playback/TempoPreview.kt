package de.ytab.playback

import de.ytab.core.Options

/** A dialog owns its preview by identity, even if a second dialog chooses the same values. */
class TempoPreview(val speed: Float, val pitch: Float) {
    init {
        require(speed in .25f..3f && pitch in .5f..2f)
    }

    internal fun applyTo(options: Options) = options.copy(speed = speed, pitch = pitch)
}

internal class PlaybackOptions {
    private var saved = Options()
    private var preview: TempoPreview? = null

    fun update(options: Options): Options {
        saved = options
        return preview?.applyTo(options) ?: options
    }

    fun listen(value: TempoPreview): Options {
        preview = value
        return value.applyTo(saved)
    }

    fun finish(value: TempoPreview, committed: Boolean): Options? {
        if (preview !== value) return null
        preview = null
        // The DataStore write can finish before the collector receives the new values.
        if (committed) saved = value.applyTo(saved)
        return saved
    }
}
