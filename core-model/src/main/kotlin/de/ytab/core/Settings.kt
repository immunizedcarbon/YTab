package de.ytab.core

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStoreFile
import java.util.Locale
import kotlinx.coroutines.flow.map
import org.json.JSONObject

private val key = stringPreferencesKey("newpipe.preferences")

private fun Preferences.json() = JSONObject(this[key] ?: "{}")

enum class AudioPreload(val key: String) {
    Off("off"),
    Unmetered("unmetered"),
    AllNetworks("all");

    companion object {
        // Preserve the explicit on/off choice in existing installations and exported preferences.
        internal fun read(value: Any?): AudioPreload? =
            when (value) {
                false -> Off
                true -> AllNetworks
                else -> entries.find { it.key == value }
            }
    }
}

data class Options(
    val theme: String = "auto_device_theme",
    val speed: Float = 1f,
    val skipSilence: Boolean = false,
    val height: Int = 0,
    val watchHistory: Boolean = true,
    val searchHistory: Boolean = true,
    val preloadAudio: AudioPreload = AudioPreload.Unmetered,
    val autoPlay: Boolean = false,
    val pitch: Float = 1f,
    val showFormats: Boolean = false,
    val grid: Boolean = false,
    val feedEvents: Boolean = true,
    val liveLanguage: String = "",
    val liveCountry: String = "",
    val searchAsYouType: Boolean = true,
)

/** Only settings with a real counterpart in this app cross the archive boundary. */
internal object SettingsCodec {
    private val themes = setOf("auto_device_theme", "light_theme", "dark_theme", "black_theme")
    private val resolutions =
        setOf(
            "best_resolution",
            "144p",
            "240p",
            "360p",
            "480p",
            "720p",
            "720p60",
            "1080p",
            "1080p60",
            "1440p",
            "2160p",
        )
    private val commonDefaults =
        mapOf(
            "theme" to "auto_device_theme",
            "default_resolution" to "best_resolution",
            "playback_skip_silence_key" to false,
            "enable_watch_history" to true,
            "enable_search_history" to true,
        )
    private val ytabDefaults =
        mapOf(
            "playback_speed_key" to 1f,
            "playback_pitch_key" to 1f,
            "ytab_preload_audio" to AudioPreload.Unmetered.key,
            "ytab_autoplay" to false,
            "ytab_show_formats" to false,
            "ytab_grid" to false,
            "ytab_feed_events" to true,
            "ytab_live_country" to "",
            "ytab_search_as_you_type" to true,
            "ytab_live_language" to "",
        )
    private val channel = Regex("UC[A-Za-z0-9_-]{22}")

    fun options(prefs: JSONObject) =
        Options(
            prefs.optString("theme", "auto_device_theme"),
            prefs
                .optDouble("playback_speed_key", 1.0)
                .toFloat()
                .takeIf { it.isFinite() }
                ?.coerceIn(.25f, 3f) ?: 1f,
            prefs.optBoolean("playback_skip_silence_key"),
            prefs.optString("default_resolution").substringBefore('p').toIntOrNull() ?: 0,
            prefs.optBoolean("enable_watch_history", true),
            prefs.optBoolean("enable_search_history", true),
            AudioPreload.read(prefs.opt("ytab_preload_audio")) ?: AudioPreload.Unmetered,
            prefs.optBoolean("ytab_autoplay", false),
            prefs
                .optDouble("playback_pitch_key", 1.0)
                .toFloat()
                .takeIf { it.isFinite() }
                ?.coerceIn(.5f, 2f) ?: 1f,
            prefs.optBoolean("ytab_show_formats"),
            prefs.optBoolean("ytab_grid"),
            prefs.optBoolean("ytab_feed_events", true),
            prefs.optString("ytab_live_language"),
            prefs.optString("ytab_live_country"),
            prefs.optBoolean("ytab_search_as_you_type", true),
        )

    private fun valid(name: String, value: Any?): Any? =
        when (name) {
            "ytab_preload_audio" -> AudioPreload.read(value)?.key
            "ytab_live_language" ->
                (value as? String)?.takeIf { it.isEmpty() || it in Locale.getISOLanguages() }
            "ytab_live_country" ->
                (value as? String)?.takeIf { it.isEmpty() || it in Locale.getISOCountries() }
            "theme" -> (value as? String)?.takeIf { it in themes }
            "default_resolution" -> (value as? String)?.takeIf { it in resolutions }
            "playback_speed_key" -> (value as? Number)?.toFloat()?.takeIf { it in .25f..3f }
            "playback_pitch_key" -> (value as? Number)?.toFloat()?.takeIf { it in .5f..2f }
            else -> value as? Boolean
        }

    // NewPipe reads speed and pitch with getFloat, but its JSON importer accepts neither a
    // Double nor an Int as a Float. Import those numbers and keep our export in ytab.json.
    fun export(input: JSONObject, privateOptions: Boolean): JSONObject =
        JSONObject().apply {
            val defaults = if (privateOptions) ytabDefaults else commonDefaults
            defaults.forEach { (name, default) ->
                put(name, valid(name, input.opt(name)) ?: default)
            }
        }

    fun groups(input: JSONObject): Map<String, Set<String>> = buildMap {
        val raw = input.optJSONObject("ytab_groups") ?: return@buildMap
        raw.keys().forEach { name ->
            if (name.isBlank() || name.length > LIBRARY_TEXT_LIMIT) return@forEach
            val ids = raw.optJSONArray(name) ?: return@forEach
            val channels = buildSet {
                repeat(ids.length()) { i ->
                    (ids.opt(i) as? String)?.takeIf(channel::matches)?.let { add(it) }
                }
            }
            if (channels.isNotEmpty()) put(name, channels)
        }
    }

    fun merge(
        local: JSONObject,
        shared: JSONObject?,
        extra: JSONObject?,
        preserve: Boolean,
    ): JSONObject =
        JSONObject().apply {
            for (name in commonDefaults.keys + ytabDefaults.keys) {
                val old = valid(name, local.opt(name))
                val incoming =
                    when (name) {
                        "ytab_live_language" ->
                            valid(name, extra?.opt(name))
                                ?: valid(
                                    name,
                                    (shared?.opt("content_language") as? String)
                                        ?.substringBefore('-')
                                        ?.lowercase(),
                                )
                        "ytab_live_country" ->
                            valid(name, extra?.opt(name))
                                ?: valid(
                                    name,
                                    (shared?.opt("content_country") as? String)?.uppercase(),
                                )
                        in commonDefaults -> valid(name, shared?.opt(name))
                        "playback_speed_key",
                        "playback_pitch_key" ->
                            valid(name, extra?.opt(name)) ?: valid(name, shared?.opt(name))
                        else -> valid(name, extra?.opt(name))
                    }
                (if (preserve) old ?: incoming else incoming ?: old)?.let { put(name, it) }
            }
        }
}

/**
 * Move existing memberships before exposing preferences. If interrupted, the union is idempotent.
 */
private class MoveChannelGroups(private val groups: ChannelGroups) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences) =
        currentData[key]?.let { JSONObject(it).has("ytab_groups") } == true

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.json()
        groups.merge(SettingsCodec.groups(prefs))
        prefs.remove("ytab_groups")
        return currentData.toMutablePreferences().apply { this[key] = prefs.toString() }
    }

    override suspend fun cleanUp() = Unit
}

class Settings(context: Context, groups: ChannelGroups) {
    private val store =
        PreferenceDataStoreFactory.create(
            migrations = listOf(MoveChannelGroups(groups)),
            produceFile = { context.preferencesDataStoreFile("player") },
        )
    val options = store.data.map { SettingsCodec.options(it.json()) }

    suspend fun ready() {
        store.fetchCurrentData()
    }

    internal suspend fun snapshot() = store.fetchCurrentData().json()

    suspend fun currentOptions() = SettingsCodec.options(snapshot())

    suspend fun export() = SettingsCodec.merge(snapshot(), null, null, true).toString()

    suspend fun import(json: JSONObject, preserveExisting: Boolean = false) {
        store.edit {
            val local = if (preserveExisting) it.json() else JSONObject()
            it[key] = SettingsCodec.merge(local, json, json, preserveExisting).toString()
        }
    }

    internal suspend fun restore(
        shared: JSONObject?,
        extra: JSONObject?,
        preserve: Boolean,
    ) {
        if (shared == null && extra == null) return
        store.edit {
            val local = it.json()
            it[key] = SettingsCodec.merge(local, shared, extra, preserve).toString()
        }
    }

    suspend fun setTempo(speed: Float, pitch: Float) {
        require(speed in .25f..3f && pitch in .5f..2f)
        store.edit {
            it[key] =
                it.json()
                    .put("playback_speed_key", speed)
                    .put("playback_pitch_key", pitch)
                    .toString()
        }
    }

    suspend fun update(name: String, value: Any) {
        store.edit { it[key] = it.json().put(name, value).toString() }
    }
}
