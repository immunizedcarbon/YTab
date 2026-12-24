package de.ytab.core

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import java.io.*
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class BackupStats(
    val subscriptions: Int,
    val playlists: Int,
    val history: Int,
    val positions: Int,
    val searches: Int,
    val entries: Int,
    val clips: Int,
    val groups: Int = 0,
    val saved: Int = 0,
)

internal data class BackupSnapshot(
    val channels: List<Subscription>,
    val lists: List<Shelf>,
    val entries: List<Entry>,
    val clips: List<Clip>,
    val visits: List<Visit>,
    val searches: List<SearchEntry>,
    val groups: Map<String, Set<String>>,
    val bookmarks: List<Bookmark> = emptyList(),
) {
    fun extra(options: JSONObject): JSONObject {
        val keys = JSONObject()
        val remote = JSONObject()
        lists.forEachIndexed { index, shelf ->
            if (shelf.remoteId.isEmpty()) keys.put((index + 1).toString(), shelf.key)
            else remote.put(shelf.remoteId, shelf.key)
        }
        val seen = visits.groupingBy { it.videoId }.fold(0L) { at, visit -> maxOf(at, visit.at) }
        val detail = JSONObject()
        for (clip in clips) {
            val video = clip.video
            // NewPipe records duration in seconds and only the history visit's timestamp.
            if (video.durationMs % 1000 != 0L || clip.changed != (seen[video.id] ?: 0L))
                detail.put(video.id, JSONArray().put(clip.changed).put(video.durationMs))
        }
        val saved = JSONObject()
        for (row in bookmarks) saved.put(row.videoId, row.savedAt)
        return JSONObject()
            .put("version", 1)
            .put("preferences", SettingsCodec.export(options, true))
            .put("playlists", keys)
            .put("remote", remote)
            .put("clips", detail)
            .put("saved", saved)
    }

    val stats
        get() =
            BackupStats(
                channels.size,
                lists.size,
                visits.size,
                clips.count { it.position > 0 },
                searches.size,
                entries.size,
                clips.size,
                groups.size,
                bookmarks.size,
            )
}

/** Only accept integer timestamps for known YouTube streams from the same database. */
internal fun readBookmarks(extra: JSONObject?, clips: List<Clip>): List<Bookmark> {
    val saved = extra?.optJSONObject("saved") ?: return emptyList()
    val seen = hashSetOf<String>()
    return buildList {
        for (clip in clips) {
            val id = clip.video.id
            val at =
                when (val value = saved.opt(id)) {
                    is Long -> value
                    is Int -> value.toLong()
                    else -> continue
                }
            if (at in 0..MAX_TIMESTAMP && VIDEO_ID.matches(id) && seen.add(id))
                add(Bookmark(id, at))
        }
    }
}

internal fun newerBookmarks(current: List<Bookmark>, incoming: List<Bookmark>): List<Bookmark> {
    val local = current.associate { it.videoId to it.savedAt }
    return incoming.filter { it.savedAt > (local[it.videoId] ?: -1L) }
}

/** NewPipe identifies a remote list by URL. Different local keys must not duplicate it. */
internal fun missingShelves(existing: List<Shelf>, incoming: List<Shelf>): List<Shelf> {
    val local = existing.associateBy { it.key }
    val remote = existing.mapTo(hashSetOf()) { it.remoteId }
    return incoming.filter { shelf ->
        val old = local[shelf.key]
        require(old == null || old.remoteId == shelf.remoteId)
        old == null && (shelf.remoteId.isEmpty() || remote.add(shelf.remoteId))
    }
}

internal fun playlistOrdinal(value: Long): Int {
    require(value >= 0 && value < Int.MAX_VALUE)
    return value.toInt()
}

/**
 * Existing order wins. Append missing occurrences in archive order, including intentional repeats.
 */
internal fun missingEntries(existing: List<Entry>, incoming: List<Entry>): List<Entry> {
    if (existing.isEmpty()) return incoming
    val copies = existing.groupingBy { it.shelf to it.videoId }.eachCount().toMutableMap()
    val next = mutableMapOf<String, Int>()
    for (entry in existing) next[entry.shelf] =
        maxOf(next[entry.shelf] ?: 0, Math.incrementExact(entry.ordinal))
    return incoming
        .sortedBy { it.ordinal }
        .mapNotNull { entry ->
            val key = entry.shelf to entry.videoId
            val count = copies[key] ?: 0
            if (count > 0) {
                copies[key] = count - 1
                null
            } else {
                val index = next[entry.shelf] ?: 0
                next[entry.shelf] = Math.incrementExact(index)
                entry.copy(ordinal = index)
            }
        }
}

internal data class ArchivePreferences(val shared: JSONObject?, val extra: JSONObject?)

/** A bounded allowlist. Archive paths are never used as filesystem paths. */
internal object BackupArchive {
    private const val DATABASE = 128 shl 20
    private const val SETTINGS = 1 shl 20
    private const val EXTRA = 8 shl 20

    fun write(file: File, shared: JSONObject, extra: JSONObject, openOutput: () -> OutputStream) {
        require(file.length() in 1..DATABASE.toLong())
        val preferences = shared.toString().encodeToByteArray()
        val metadata = extra.toString().encodeToByteArray()
        require(preferences.size <= SETTINGS && metadata.size <= EXTRA)
        // Opening a document for writing may already truncate it. Validate first.
        ZipOutputStream(openOutput().buffered()).use { zip ->
            zip.putNextEntry(ZipEntry("newpipe.db"))
            file.inputStream().use { it.copyTo(zip) }
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("preferences.json"))
            zip.write(preferences)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("ytab.json"))
            zip.write(metadata)
            zip.closeEntry()
        }
    }

    // Android JSONObject parses recursively. Check nesting and string boundaries first.
    private fun json(bytes: ByteArray): JSONObject {
        val input = bytes.decodeToString(throwOnInvalidSequence = true).trim()
        require(input.startsWith('{') && input.endsWith('}'))
        var depth = 0
        var quoted = false
        var escaped = false
        for ((i, c) in input.withIndex()) {
            if (quoted) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else
                when (c) {
                    '"' -> quoted = true
                    '{',
                    '[' -> require(++depth <= 12)
                    '}',
                    ']' -> require(--depth > 0 || depth == 0 && i == input.lastIndex)
                    '/',
                    '#',
                    '\'' -> error("Invalid JSON")
                }
        }
        require(depth == 0 && !quoted)
        return JSONObject(input)
    }

    fun extract(input: InputStream, file: File, onlyDatabase: Boolean = false): ArchivePreferences {
        var shared: JSONObject? = null
        var extra: JSONObject? = null
        val names = mutableSetOf<String>()
        ZipInputStream(input.buffered()).use { zip ->
            val buffer = ByteArray(32768)
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                require(names.add(name) && (!onlyDatabase || name == "newpipe.db"))
                val limit =
                    when (name) {
                        "newpipe.db" -> DATABASE
                        "preferences.json",
                        "newpipe.settings" -> SETTINGS
                        "ytab.json" -> EXTRA
                        else -> error("Unsupported archive entry")
                    }
                require(entry.size <= limit)
                val output =
                    if (name == "newpipe.db") file.outputStream() else ByteArrayOutputStream()
                output.use {
                    var written = 0
                    while (true) {
                        val count = zip.read(buffer)
                        if (count < 0) break
                        written += count
                        require(written <= limit)
                        // Legacy serialized Java objects are discarded without interpretation.
                        if (name != "newpipe.settings") it.write(buffer, 0, count)
                    }
                }
                when (name) {
                    "preferences.json" ->
                        shared = json((output as ByteArrayOutputStream).toByteArray())
                    "ytab.json" ->
                        extra =
                            json((output as ByteArrayOutputStream).toByteArray()).also {
                                require(it.opt("version") == 1)
                            }
                }
                zip.closeEntry()
            }
        }
        require("newpipe.db" in names && file.length() > 0)
        return ArchivePreferences(shared, extra)
    }
}

class NewPipeBackup(
    private val context: Context,
    private val db: LibraryDb,
    private val prefs: Settings,
) {
    private val dao = db.library()

    suspend fun restore(input: InputStream, preserveLocalSettings: Boolean = false) =
        withContext(Dispatchers.IO) {
            temporary { file ->
                prefs.ready()
                val archive = BackupArchive.extract(input, file)
                val snapshot =
                    SQLiteDatabase.openDatabase(
                            file.path,
                            null,
                            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                        )
                        .use { Reader(it).read(archive.extra) }
                db.withWriteTransaction {
                    val lists = missingShelves(dao.lists(), snapshot.lists)
                    val current = dao.clips().associateBy { it.video.id }
                    val merged =
                        snapshot.clips.map { incoming ->
                            val old = current[incoming.video.id] ?: return@map incoming
                            val last =
                                Resume(old.changed, old.position) join
                                    Resume(incoming.changed, incoming.position)
                            old.copy(
                                video = old.video.withMissingDetailsFrom(incoming.video),
                                position = last.position,
                                changed = last.timestamp,
                            )
                        }
                    dao.updateClips(merged)
                    if (snapshot.bookmarks.isNotEmpty())
                        dao.putBookmarks(newerBookmarks(dao.bookmarks(), snapshot.bookmarks))
                    dao.addVisits(snapshot.visits)
                    dao.subscribe(snapshot.channels)
                    db.groups().merge(snapshot.groups)
                    dao.addLists(lists)
                    if (snapshot.entries.isNotEmpty())
                        dao.addEntries(missingEntries(dao.entries(), snapshot.entries))
                    dao.addSearches(snapshot.searches)
                }
                prefs.restore(
                    archive.shared,
                    archive.extra?.optJSONObject("preferences"),
                    preserveLocalSettings,
                )
                snapshot.stats
            }
        }

    suspend fun export(openOutput: () -> OutputStream) =
        withContext(Dispatchers.IO) {
            val options = prefs.snapshot()
            val snapshot = db.withReadTransaction {
                val channels = dao.subscriptions()
                val groups = db.groups().snapshot()
                BackupSnapshot(
                    channels,
                    dao.lists(),
                    dao.entries(),
                    dao.clips(),
                    dao.visits(),
                    dao.queries(),
                    groups,
                    dao.bookmarks(),
                )
            }
            temporary { file ->
                val extra = snapshot.extra(options)
                SQLiteDatabase.openOrCreateDatabase(file, null).use {
                    write(it, snapshot)
                    // Apply the very same limits and schema checks before reporting a usable ZIP.
                    val checked = Reader(it).read(extra)
                    check(checked.stats == snapshot.stats)
                    check(checked.bookmarks.toSet() == snapshot.bookmarks.toSet())
                }
                BackupArchive.write(file, SettingsCodec.export(options, false), extra, openOutput)
            }
            snapshot.stats
        }

    private inline fun <T> temporary(block: (File) -> T): T {
        val file = File.createTempFile("newpipe-", ".db", context.cacheDir)
        try {
            return block(file)
        } finally {
            SQLiteDatabase.deleteDatabase(file)
        }
    }

    /** Only the migration build calls this path. Never reads history, playlists or positions. */
    suspend fun restoreSubscriptions(input: InputStream) =
        withContext(Dispatchers.IO) {
            temporary { file ->
                prefs.ready()
                BackupArchive.extract(input, file, onlyDatabase = true)
                val rows =
                    SQLiteDatabase.openDatabase(
                            file.path,
                            null,
                            SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                        )
                        .use { Reader(it).subscriptions() }
                val incoming = rows.mapTo(mutableSetOf()) { it.id }
                require(incoming.isNotEmpty())
                db.withWriteTransaction {
                    val expected = dao.subscriptions().mapTo(mutableSetOf()) { it.id } + incoming
                    dao.subscribe(rows)
                    val result = dao.subscriptions()
                    check(result.size == expected.size && result.all { it.id in expected })
                    incoming.size to result.size
                }
            }
        }

    /** Bound materialized rows as well as file bytes, especially for joins. */
    private class Reader(private val sqlite: SQLiteDatabase) {
        private var remainingRows = 400_000
        private var remainingChars = 24 shl 20

        private fun <T> SQLiteDatabase.select(sql: String, row: Cursor.() -> T?) =
            rawQuery("$sql LIMIT 200001", null).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) {
                        require(cursor.position < 200_000 && --remainingRows >= 0)
                        cursor.row()?.let { add(it) }
                    }
                }
            }

        private fun Cursor.text(index: Int): String {
            val value = getString(index).orEmpty()
            require(value.length <= LIBRARY_TEXT_LIMIT)
            remainingChars -= value.length
            require(remainingChars >= 0)
            return value
        }

        private fun String.channelId() =
            substringBefore('?')
                .trimEnd('/')
                .substringAfterLast('/')
                .takeIf { CHANNEL.matches(it) }
                .orEmpty()

        private fun String.videoId(): String? {
            val uri = Uri.parse(this)
            if (!uri.isHierarchical) return null
            val id =
                uri.getQueryParameter("v")
                    ?: when {
                        uri.host == "youtu.be" -> uri.lastPathSegment
                        uri.pathSegments.firstOrNull() in setOf("shorts", "live", "embed") ->
                            uri.pathSegments.getOrNull(1)
                        else -> null
                    }
            return id?.takeIf(VIDEO_ID::matches)
        }

        fun subscriptions(): List<Subscription> =
            with(sqlite) {
                require(version == 9)
                require(
                    select(
                            "SELECT name FROM sqlite_master WHERE type IN ('view','trigger') OR upper(sql) LIKE '%VIRTUAL%TABLE%'"
                        ) {
                            text(0)
                        }
                        .isEmpty()
                )
                select("SELECT url,name,avatar_url FROM subscriptions WHERE service_id=0") {
                        val id =
                            text(0).channelId().ifEmpty {
                                return@select null
                            }
                        Subscription(id, text(1), text(2).safeImageUrl())
                    }
                    .distinctBy { it.id }
            }

        fun read(extra: JSONObject?): BackupSnapshot =
            with(sqlite) {
                val channels = subscriptions()
                val groups = linkedMapOf<String, MutableSet<String>>()
                select(
                    """SELECT g.name,s.url FROM feed_group g
                JOIN feed_group_subscription_join j ON j.group_id=g.uid
                JOIN subscriptions s ON s.uid=j.subscription_id WHERE s.service_id=0
                ORDER BY g.sort_order,g.uid,s.uid"""
                ) {
                    val name = text(0)
                    val id = text(1).channelId()
                    if (name.isNotBlank() && id.isNotEmpty())
                        groups.getOrPut(name) { linkedSetOf() }.add(id)
                    null
                }
                val ids = HashMap<Long, String>()
                val clips =
                    select(
                        """SELECT s.uid,s.url,s.title,s.uploader,s.uploader_url,s.thumbnail_url,s.duration,
            s.upload_date,st.progress_time,h.lastSeen FROM streams s
            LEFT JOIN stream_state st ON st.stream_id=s.uid
            LEFT JOIN (SELECT stream_id,MAX(access_date) AS lastSeen FROM stream_history GROUP BY stream_id) h
            ON h.stream_id=s.uid WHERE s.service_id=0"""
                    ) {
                        val id = text(1).videoId() ?: return@select null
                        require(ids.put(getLong(0), id) == null)
                        val detail = extra?.optJSONObject("clips")?.optJSONArray(id)
                        val duration = getLong(6).coerceIn(0, 31536000) * 1000
                        val precise =
                            detail?.optLong(1, -1L)?.takeIf { it in duration..duration + 999 }
                                ?: duration
                        val changed =
                            detail?.optLong(0, -1L)?.takeIf { it in 0..MAX_TIMESTAMP }
                                ?: getLong(9).coerceIn(0, MAX_TIMESTAMP)
                        Clip(
                            Video(
                                id,
                                text(2),
                                text(3),
                                text(4).channelId(),
                                text(5).safeImageUrl(),
                                precise,
                                getLong(7),
                            ),
                            getLong(8).coerceIn(0, 31_536_000_000L),
                            changed,
                        )
                    }
                val visits =
                    select("SELECT stream_id,access_date,repeat_count FROM stream_history") {
                        Visit(ids[getLong(0)] ?: return@select null, getLong(1), getInt(2))
                    }
                val keys = mutableMapOf<Long, String>()
                val lists =
                    select(
                        """SELECT uid,name,NULL AS url,display_index,0 AS remote FROM playlists
                UNION ALL SELECT uid,name,url,display_index,1 FROM remote_playlists WHERE service_id=0
                ORDER BY display_index,remote,uid"""
                    ) {
                        val uid = getLong(0)
                        val name = text(1)
                        if (getInt(4) == 0) {
                            val key =
                                extra?.optJSONObject("playlists")?.opt(uid.toString()) as? String
                                    ?: "np/$uid/$name"
                            require(keys.put(uid, key) == null)
                            Shelf(key, name)
                        } else {
                            val uri = Uri.parse(text(2))
                            if (!uri.isHierarchical) return@select null
                            val id =
                                uri.getQueryParameter("list")?.takeIf(PLAYLIST_ID::matches)
                                    ?: return@select null
                            val key = extra?.optJSONObject("remote")?.opt(id) as? String ?: "yt/$id"
                            Shelf(key, name, id)
                        }
                    }
                require(lists.all(Shelf::valid) && lists.distinctBy { it.key }.size == lists.size)
                var previous: Entry? = null
                val entries =
                    select(
                        """SELECT playlist_id,join_index,stream_id FROM playlist_stream_join
                        ORDER BY playlist_id,join_index"""
                    ) {
                        val shelf = keys[getLong(0)] ?: return@select null
                        val video = ids[getLong(2)] ?: return@select null
                        require(getType(1) == Cursor.FIELD_TYPE_INTEGER)
                        val ordinal = playlistOrdinal(getLong(1))
                        require(previous?.shelf != shelf || previous?.ordinal != ordinal)
                        Entry(shelf, ordinal, video).also { previous = it }
                    }
                val searches =
                    select("SELECT search,creation_date FROM search_history WHERE service_id=0") {
                        SearchEntry(text(0), getLong(1))
                    }
                BackupSnapshot(
                    channels,
                    lists,
                    entries,
                    clips,
                    visits,
                    searches,
                    groups,
                    readBookmarks(extra, clips),
                )
            }
    }

    private fun write(sqlite: SQLiteDatabase, data: BackupSnapshot) =
        with(sqlite) {
            disableWriteAheadLogging()
            beginTransaction()
            try {
                context.assets.open("newpipe-v9.sql").bufferedReader().useLines { lines ->
                    lines.filter(String::isNotBlank).forEach { execSQL(it) }
                }
                version = 9
                val ids = HashMap<String, Long>()
                data.clips.forEachIndexed { index, clip ->
                    val v = clip.video
                    val id = index + 1L
                    ids[v.id] = id
                    execSQL(
                        """INSERT INTO streams(uid,service_id,url,title,stream_type,duration,uploader,
                    uploader_url,thumbnail_url,upload_date) VALUES(?,0,?,?,'VIDEO_STREAM',?,?,?,?,?)""",
                        arrayOf<Any?>(
                            id,
                            "https://www.youtube.com/watch?v=${v.id}",
                            v.title,
                            v.durationMs / 1000,
                            v.channel,
                            v.channelId.takeIf(String::isNotEmpty)?.let { CHANNEL_BASE + it },
                            v.thumbnail,
                            v.publishedMs.takeIf { it > 0 },
                        ),
                    )
                    if (clip.position > 0)
                        execSQL(
                            "INSERT INTO stream_state VALUES(?,?)",
                            arrayOf<Any?>(id, clip.position),
                        )
                }
                for (v in data.visits) execSQL(
                    "INSERT INTO stream_history VALUES(?,?,?)",
                    arrayOf<Any?>(ids.getValue(v.videoId), v.at, v.repeats),
                )
                val channels = hashMapOf<String, Long>()
                data.channels.forEachIndexed { index, c ->
                    val uid = index + 1L
                    channels[c.id] = uid
                    execSQL(
                        """INSERT INTO subscriptions(uid,service_id,url,name,avatar_url,notification_mode)
                    VALUES(?,0,?,?,?,0)""",
                        arrayOf<Any?>(uid, CHANNEL_BASE + c.id, c.name, c.avatar),
                    )
                }
                data.groups.entries.forEachIndexed { index, (name, members) ->
                    val uid = index + 1L
                    execSQL(
                        "INSERT INTO feed_group(uid,name,icon_id,sort_order) VALUES(?,?,0,?)",
                        arrayOf<Any?>(uid, name, index),
                    )
                    for (member in members) execSQL(
                        "INSERT INTO feed_group_subscription_join(group_id,subscription_id) VALUES(?,?)",
                        arrayOf<Any?>(uid, channels.getValue(member)),
                    )
                }
                val keys = HashMap<String, Long>()
                val covers = HashMap<String, Long>()
                // dao.entries() is ordered by shelf and ordinal, as in NewPipe's playlist editor.
                data.entries.forEach { covers.putIfAbsent(it.shelf, ids.getValue(it.videoId)) }
                data.lists.forEachIndexed { index, shelf ->
                    val id = index + 1L
                    if (shelf.remoteId.isEmpty()) {
                        keys[shelf.key] = id
                        execSQL(
                            "INSERT INTO playlists(uid,name,is_thumbnail_permanent,thumbnail_stream_id,display_index) VALUES(?,?,0,?,?)",
                            arrayOf<Any?>(id, shelf.name, covers[shelf.key] ?: -1L, index),
                        )
                    } else
                        execSQL(
                            "INSERT INTO remote_playlists(service_id,name,url,display_index) VALUES(0,?,?,?)",
                            arrayOf<Any?>(
                                shelf.name,
                                "https://www.youtube.com/playlist?list=${shelf.remoteId}",
                                index,
                            ),
                        )
                }
                for (e in data.entries) execSQL(
                    "INSERT INTO playlist_stream_join VALUES(?,?,?)",
                    arrayOf<Any?>(keys.getValue(e.shelf), ids.getValue(e.videoId), e.ordinal),
                )
                for (q in data.searches) execSQL(
                    "INSERT INTO search_history(creation_date,service_id,search) VALUES(?,0,?)",
                    arrayOf<Any?>(q.at, q.term),
                )
                setTransactionSuccessful()
            } finally {
                endTransaction()
            }
        }

    companion object {
        private val CHANNEL = Regex("UC[a-zA-Z0-9_-]{22}")
        private const val CHANNEL_BASE = "https://www.youtube.com/channel/"
    }
}
