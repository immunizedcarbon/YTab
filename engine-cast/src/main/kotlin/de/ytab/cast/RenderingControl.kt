package de.ytab.cast

import kotlin.math.roundToInt

/** Volume units and supported SOAP actions come from the renderer's service description. */
internal data class RenderingControl(
    val min: Int,
    val max: Int,
    val step: Int,
    val canMute: Boolean,
) {
    val hasLevel
        get() = max > min

    fun level(value: Int): Float? =
        if (hasLevel && value in min..max) (value - min).toFloat() / (max - min) else null

    fun value(level: Float): Int =
        (min + (level.coerceIn(0f, 1f) * (max - min) / step).roundToInt() * step).coerceIn(min, max)

    companion object {
        fun parse(xml: String): RenderingControl {
            val names =
                Regex("<name>\\s*(\\w+)\\s*</name>")
                    .findAll(xml.substringBefore("</actionList>"))
                    .map { it.groupValues[1] }
                    .toSet()
            val mute = "GetMute" in names && "SetMute" in names
            val volume =
                xml.split("<stateVariable")
                    .drop(1)
                    .map { it.substringBefore("</stateVariable>") }
                    .firstOrNull { it.field("name") == "Volume" }
            val min = volume?.field("minimum")?.toIntOrNull()
            val max = volume?.field("maximum")?.toIntOrNull()
            val step = volume?.field("step")?.toIntOrNull() ?: 1
            if (
                min == null ||
                    max == null ||
                    min !in 0..65534 ||
                    max !in min + 1..65535 ||
                    step !in 1..(max - min) ||
                    "SetVolume" !in names ||
                    "GetVolume" !in names
            )
                return RenderingControl(0, 0, 1, mute)
            return RenderingControl(min, max, step, mute)
        }
    }
}

internal fun String.field(key: String) =
    Regex("<$key>([^<]{0,2048})</$key>", RegexOption.IGNORE_CASE)
        .find(this)
        ?.groupValues
        ?.get(1)
        ?.trim()
