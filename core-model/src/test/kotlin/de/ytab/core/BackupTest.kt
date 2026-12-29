package de.ytab.core

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class BackupTest {
    @TempDir lateinit var folder: File

    private fun newFile() = File.createTempFile("archive-", ".db", folder)
    private val one = "UC" + "A".repeat(22)
    private val two = "UC" + "B".repeat(22)

    @Test
    fun unsupportedSearchesDoNotBlockBackingUpTheRestOfTheHistory() {
        val short = SearchEntry("example", 1L)
        val atLimit = SearchEntry("🎬".repeat(2048), 2L)
        val history =
            listOf(
                short,
                SearchEntry("x".repeat(4097), 3L),
                atLimit,
                atLimit.copy(term = atLimit.term + "x"),
                SearchEntry("before\u0000after", 4L),
                short.copy(at = 5L),
            )
        assertEquals(listOf(short, atLimit, short.copy(at = 5L)), history.storableSearches())
    }

    @Test
    fun invalidArchiveDoesNotOpenOrTruncateTheDestination() {
        val destination = newFile().apply { writeText("previous backup") }
        val database = newFile()
        fun write(settings: JSONObject) =
            BackupArchive.write(database, settings, JSONObject()) { destination.outputStream() }

        assertThrows(IllegalArgumentException::class.java) { write(JSONObject()) }
        database.writeText("database")
        assertThrows(IllegalArgumentException::class.java) {
            write(JSONObject().put("large", "a".repeat(1 shl 20)))
        }
        assertEquals("previous backup", destination.readText())
    }

    @Test
    fun mergePreservesBothOrdersAndDuplicateOccurrences() {
        val current = listOf(Entry("a", 0, "local"), Entry("a", 2, "shared"))
        val incoming =
            listOf(Entry("a", 0, "new"), Entry("a", 1, "shared"), Entry("a", 2, "shared"))
        val additions = missingEntries(current, incoming)
        assertEquals(listOf(Entry("a", 3, "new"), Entry("a", 4, "shared")), additions)
        assertTrue(missingEntries(current + additions, incoming).isEmpty())
    }

    @Test
    fun shelfKeysCannotChangeKindOrIntroduceDuplicateRemoteUrls() {
        val local = Shelf("local", "My list")
        val remote = Shelf("imported", "Online", "PL123")
        val other = Shelf("new", "My list")
        val before = listOf(local, remote)
        val incoming = listOf(local.copy(name = "Older name"), remote.copy(key = "yt/PL123"), other)
        assertEquals(listOf(other), missingShelves(before, incoming))
        assertTrue(missingShelves(before + other, incoming).isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            missingShelves(before, listOf(remote.copy(key = local.key)))
        }
        assertFalse(Shelf(" ", "Bad key").valid())
        assertFalse(Shelf("list\u0000suffix", "Invalid").valid())
        assertFalse(Shelf("list", "Invalid", "PL123&v=123").valid())
        assertFalse(Shelf("list", "a".repeat(4097)).valid())
    }

    @Test
    fun playlistOrdinalsAreCheckedBeforeNarrowingToRoomIntegers() {
        assertEquals(0, playlistOrdinal(0))
        assertEquals(Int.MAX_VALUE - 1, playlistOrdinal(Int.MAX_VALUE - 1L))
        for (invalid in listOf(-1L, Int.MAX_VALUE.toLong(), 1L shl 32, Long.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { playlistOrdinal(invalid) }
        }
    }

    private fun archive(vararg parts: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, value) in parts) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(value)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun newPipePreferencesAreTypedAndPrivateOptionsStayLocal() {
        val local = JSONObject().put("ytab_grid", true).put("enable_search_history", false)
        val data =
            JSONObject()
                .put("theme", "black_theme")
                .put("default_resolution", "1080p60")
                .put("enable_search_history", "true")
                .put("enable_watch_history", false)
                .put("playback_speed_key", 1.25)
                .put("playback_pitch_key", 5)
                .put("ytab_grid", false)
                .put("unsupported", "unused")
        val merged = SettingsCodec.merge(local, data, null, false)
        assertEquals(Options(), SettingsCodec.options(JSONObject()))
        assertEquals(
            Options(
                theme = "black_theme",
                speed = 1.25f,
                height = 1080,
                watchHistory = false,
                searchHistory = false,
                grid = true,
            ),
            SettingsCodec.options(merged),
        )
        assertTrue(merged.getBoolean("ytab_grid"))
        assertFalse(merged.getBoolean("enable_search_history"))
        assertFalse(merged.getBoolean("enable_watch_history"))
        assertEquals(1.25, merged.getDouble("playback_speed_key"), 0.0)
        assertFalse(merged.has("playback_pitch_key"))
        assertFalse(merged.has("unsupported"))
        val shared = SettingsCodec.export(merged, false)
        assertEquals("1080p60", shared.getString("default_resolution"))
        assertEquals("black_theme", shared.getString("theme"))
        assertFalse(shared.has("playback_speed_key"))
        assertFalse(shared.has("ytab_grid"))
        assertFalse(shared.has("unsupported"))
        assertEquals(1.25, SettingsCodec.export(merged, true).getDouble("playback_speed_key"), 0.0)
    }

    @Test
    fun fullAudioPreloadingDefaultsToUnmeteredAndRoundTripsOnlyInYTab() {
        val key = "ytab_preload_audio"
        val defaults = JSONObject()
        assertEquals(AudioPreload.Unmetered, SettingsCodec.options(defaults).preloadAudio)
        for (mode in AudioPreload.entries) {
            val prefs = JSONObject().put(key, mode.key)
            assertFalse(SettingsCodec.export(prefs, false).has(key))
            val extra = SettingsCodec.export(prefs, true)
            val restored = SettingsCodec.merge(defaults, null, extra, false)
            assertEquals(mode, SettingsCodec.options(restored).preloadAudio)
        }
        fun read(value: Any) = SettingsCodec.options(JSONObject().put(key, value)).preloadAudio
        assertEquals(AudioPreload.Off, read(false))
        assertEquals(AudioPreload.AllNetworks, read(true))
        assertEquals(AudioPreload.Unmetered, read("true"))
        assertEquals(AudioPreload.Unmetered, read("unknown"))
    }

    @Test
    fun automaticSearchRoundTripsSeparatelyFromHistory() {
        val key = "ytab_search_as_you_type"
        val defaults = JSONObject()
        assertTrue(SettingsCodec.options(defaults).searchAsYouType)
        val local = JSONObject().put(key, false)
        val shared = SettingsCodec.export(local, false)
        assertFalse(shared.has(key))
        val extra = SettingsCodec.export(local, true)
        val restored = SettingsCodec.options(SettingsCodec.merge(defaults, shared, extra, false))
        assertFalse(restored.searchAsYouType)
        assertTrue(restored.searchHistory)
        assertFalse(SettingsCodec.options(SettingsCodec.merge(local, shared, null, false)).searchAsYouType)
    }

    @Test
    fun movingGroupsOutOfPreferencesKeepsLocalOptions() {
        val local =
            JSONObject()
                .put("theme", "light_theme")
                .put(
                    "ytab_groups",
                    JSONObject().put("News", JSONArray().put(one).put("not a channel")),
                )
        val common = JSONObject().put("theme", "dark_theme").put("enable_watch_history", false)
        val extra = JSONObject().put("ytab_preload_audio", false).put("playback_pitch_key", 1.3)
        assertEquals(mapOf("News" to setOf(one)), SettingsCodec.groups(local))
        fun merge(input: JSONObject) = SettingsCodec.merge(input, common, extra, true)
        val twice = merge(merge(local))
        assertEquals("light_theme", twice.getString("theme"))
        assertFalse(twice.getBoolean("enable_watch_history"))
        assertEquals(AudioPreload.Off, SettingsCodec.options(twice).preloadAudio)
        assertEquals(1.3, twice.getDouble("playback_pitch_key"), .00001)
        assertFalse(twice.has("ytab_groups"))
    }

    @Test
    fun groupImportUnifiesSpellingAndFiltersMissingSubscriptions() {
        val incoming =
            linkedMapOf(
                " news  " to setOf(one, "missing"),
                "NEWS" to setOf(one, two),
                "  Sport " to setOf(two),
                "sport" to setOf(one),
                "\u200B" to setOf(two),
            )
        val members = mergeMemberships(listOf("News"), incoming, setOf(one, two))
        assertEquals(
            listOf(
                ChannelMembership("News", one),
                ChannelMembership("News", two),
                ChannelMembership("Sport", two),
                ChannelMembership("Sport", one),
            ),
            members,
        )
    }

    @Test
    fun separateYtabFilePreservesKeysAndPreciseResumeTimes() {
        val clip =
            Clip(
                Video("abcdefghijk", "Synthetic", durationMs = 120_032),
                position = 6743,
                changed = 25,
            )
        val snapshot =
            BackupSnapshot(
                listOf(Subscription(one, "Example")),
                listOf(Shelf("remote-key", "Remote", "PL123"), Shelf("local-key", "Local")),
                listOf(Entry("local-key", 0, clip.video.id), Entry("local-key", 1, clip.video.id)),
                listOf(clip),
                listOf(Visit(clip.video.id, 10)),
                emptyList(),
                mapOf("News" to setOf(one)),
            )
        val options = JSONObject().put("ytab_autoplay", true).put("playback_pitch_key", 1.25)
        val file = newFile().apply { writeText("synthetic database payload") }
        val bytes = ByteArrayOutputStream()
        BackupArchive.write(file, SettingsCodec.export(options, false), snapshot.extra(options)) {
            bytes
        }
        val names =
            ZipInputStream(bytes.toByteArray().inputStream()).use { zip ->
                generateSequence { zip.nextEntry?.name }.toList()
            }
        assertEquals(listOf("newpipe.db", "preferences.json", "ytab.json"), names)
        val copy = newFile()
        val imported = BackupArchive.extract(bytes.toByteArray().inputStream(), copy)
        assertArrayEquals(file.readBytes(), copy.readBytes())
        assertFalse(requireNotNull(imported.shared).has("ytab_autoplay"))
        val extra = requireNotNull(imported.extra)
        assertTrue(extra.getJSONObject("preferences").getBoolean("ytab_autoplay"))
        assertEquals("local-key", extra.getJSONObject("playlists").getString("2"))
        assertEquals("remote-key", extra.getJSONObject("remote").getString("PL123"))
        val detail = extra.getJSONObject("clips").getJSONArray(clip.video.id)
        assertEquals(25L, detail.getLong(0))
        assertEquals(120_032L, detail.getLong(1))
        assertEquals(2, snapshot.stats.entries)
        assertEquals(1, snapshot.stats.groups)
    }

    @Test
    fun bookmarkWithoutHistoryRoundTripsOnlyInYtabMetadata() {
        val clip = Clip(Video("abcdefghijk", "Saved", durationMs = 35_789))
        val bookmark = Bookmark(clip.video.id, 1_798_000_000_000L)
        val snapshot =
            BackupSnapshot(
                emptyList(),
                emptyList(),
                emptyList(),
                listOf(clip),
                emptyList(),
                emptyList(),
                emptyMap(),
                listOf(bookmark),
            )
        val file = newFile().apply { writeText("synthetic database payload") }
        val out = ByteArrayOutputStream()
        val options = JSONObject()
        BackupArchive.write(file, SettingsCodec.export(options, false), snapshot.extra(options)) {
            out
        }
        val imported = BackupArchive.extract(out.toByteArray().inputStream(), newFile())
        assertEquals(1, snapshot.stats.saved)
        assertEquals(0, snapshot.stats.history)
        assertEquals(0, snapshot.stats.positions)
        assertEquals(0, snapshot.stats.playlists)
        assertFalse(requireNotNull(imported.shared).has("saved"))
        assertEquals(listOf(bookmark), readBookmarks(imported.extra, snapshot.clips))
        assertTrue(readBookmarks(null, snapshot.clips).isEmpty())
        assertTrue(readBookmarks(JSONObject().put("version", 1), snapshot.clips).isEmpty())
    }

    @Test
    fun onlyExistingVideosAndBoundedIntegerTimestampsCanBecomeBookmarks() {
        val clips = (0..6).map { Clip(Video("abcdefghij$it", "Example")) }
        val saved =
            JSONObject()
                .put("abcdefghij0", 25)
                .put("abcdefghij1", -1)
                .put("abcdefghij2", MAX_TIMESTAMP + 1)
                .put("abcdefghij3", "100")
                .put("abcdefghij4", 1.5)
                .put("abcdefghij5", true)
                .put("abcdefghij6", JSONObject.NULL)
                .put("abcdefghij7", 25)
                .put("not a video", 25)
        val extra = JSONObject().put("saved", saved)
        val rows = clips + clips.first() + Clip(Video("not a video", "Invalid"))
        assertEquals(listOf(Bookmark("abcdefghij0", 25)), readBookmarks(extra, rows))
        assertTrue(readBookmarks(JSONObject().put("saved", JSONArray()), rows).isEmpty())
    }

    @Test
    fun bookmarkMergeKeepsLatestTimeAndIgnoresRepeatedImports() {
        val current = listOf(Bookmark("abcdefghij1", 10), Bookmark("abcdefghij2", 20))
        val incoming =
            listOf(
                Bookmark("abcdefghij1", 5),
                Bookmark("abcdefghij2", 25),
                Bookmark("abcdefghij3", 0),
            )
        val changes = newerBookmarks(current, incoming)
        assertEquals(incoming.drop(1), changes)
        val merged = (current + changes).associateBy { it.videoId }.values.toList()
        assertEquals(listOf(10L, 25L, 0L), merged.map { it.savedAt })
        assertTrue(newerBookmarks(merged, incoming).isEmpty())
        assertTrue(newerBookmarks(merged, current).isEmpty())
    }

    @Test
    fun legacyJavaPayloadIsDiscardedAndSubscriptionImportStaysDatabaseOnly() {
        val db = "newpipe.db" to byteArrayOf(1)
        val entries =
            archive(
                db,
                "newpipe.settings" to byteArrayOf(-84, -19, 0, 5),
                "preferences.json" to """{"theme":"dark_theme"}""".toByteArray(),
            )
        val result = BackupArchive.extract(entries.inputStream(), newFile())
        assertEquals("dark_theme", result.shared?.getString("theme"))
        assertNull(result.extra)
        assertThrows(IllegalArgumentException::class.java) {
            BackupArchive.extract(entries.inputStream(), newFile(), onlyDatabase = true)
        }
        assertNull(BackupArchive.extract(archive(db).inputStream(), newFile(), true).shared)
    }

    @Test
    fun rejectsHiddenPathsOversizeInflatedDataAndUnsafeJsonShapes() {
        val db = "newpipe.db" to byteArrayOf(1)
        val invalid =
            listOf(
                archive(db, "../extra.json" to byteArrayOf()),
                archive(db, "newpipe.settings" to ByteArray((1 shl 20) + 1)),
                archive(
                    db,
                    "preferences.json" to ("{".repeat(200) + "}".repeat(200)).toByteArray(),
                ),
                archive(db, "preferences.json" to "{}{}".toByteArray()),
                archive(db, "ytab.json" to """{"version":2}""".toByteArray()),
                archive("preferences.json" to "{}".toByteArray()),
            )
        for (bytes in invalid) {
            assertThrows(RuntimeException::class.java) {
                BackupArchive.extract(bytes.inputStream(), newFile())
            }
        }
    }
}
