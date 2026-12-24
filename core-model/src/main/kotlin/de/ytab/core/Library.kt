package de.ytab.core

import android.content.Context
import androidx.room3.*
import java.net.URI
import java.net.URISyntaxException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

internal const val MAX_TIMESTAMP = 4_102_444_800_000L
internal const val LIBRARY_TEXT_LIMIT = 4096
internal val PLAYLIST_ID = Regex("[a-zA-Z0-9_-]{2,100}")

/** A timestamp and a deterministic tie break form a total order. A newer seek may go backwards. */
data class Resume(val timestamp: Long, val position: Long) {
    infix fun join(other: Resume) =
        if (compareValuesBy(this, other, Resume::timestamp, Resume::position) >= 0) this else other
}

/** Small projection shared by feed, channel, playlist and search thumbnails. */
data class WatchPosition(val id: String, val position: Long, val durationMs: Long) {
    fun fraction(fallbackDuration: Long): Float {
        val duration = durationMs.takeIf { it > 0 } ?: fallbackDuration
        return if (position <= 0L || duration <= 0L) 0f
        else (position.toFloat() / duration).coerceIn(0f, 1f)
    }
}

interface WatchHistory {
    suspend fun watchPosition(id: String): WatchPosition?

    /** A null visit refreshes details during an existing visit. */
    suspend fun save(video: Video, position: Long, timestamp: Long, visit: Long?)

    suspend fun savePosition(id: String, position: Long, timestamp: Long)
}

data class PlaylistItem(@Embedded val clip: Clip, val ordinal: Int)

data class SavedVideo(@Embedded val clip: Clip, val savedAt: Long)

@Entity(primaryKeys = ["id"])
data class Clip(@Embedded val video: Video, val position: Long = 0, val changed: Long = 0)

@Entity(
    foreignKeys =
        [
            ForeignKey(
                entity = Clip::class,
                parentColumns = ["id"],
                childColumns = ["videoId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
    indices = [Index("savedAt")],
)
data class Bookmark(@PrimaryKey val videoId: String, val savedAt: Long)

/** Availability is a local observation, never supplied by an archive. */
@Entity(
    foreignKeys =
        [
            ForeignKey(
                entity = Clip::class,
                parentColumns = ["id"],
                childColumns = ["videoId"],
                onDelete = ForeignKey.CASCADE,
            )
        ]
)
data class UnavailableVideo(@PrimaryKey val videoId: String)

@Entity(primaryKeys = ["videoId", "at"], indices = [Index("at")])
data class Visit(val videoId: String, val at: Long, val repeats: Int = 1)

@Entity
data class Subscription(@PrimaryKey val id: String, val name: String, val avatar: String = "")

@Entity data class Shelf(@PrimaryKey val key: String, val name: String, val remoteId: String = "")

/** Older NewPipe archives may contain names made solely of spaces or invisible characters. */
fun String.hasVisibleName() =
    length in 1..LIBRARY_TEXT_LIMIT &&
        '\u0000' !in this &&
        codePoints().anyMatch {
            !Character.isWhitespace(it) &&
                !Character.isSpaceChar(it) &&
                !Character.isIdentifierIgnorable(it) &&
                it !in 0xFE00..0xFE0F &&
                it != 0x2800
        }

internal fun Shelf.valid() =
    key.isNotBlank() &&
        key.length <= 8192 &&
        '\u0000' !in key &&
        name.length <= LIBRARY_TEXT_LIMIT &&
        '\u0000' !in name &&
        (remoteId.isEmpty() || PLAYLIST_ID.matches(remoteId))

@Entity(primaryKeys = ["shelf", "ordinal"], indices = [Index("videoId")])
data class Entry(val shelf: String, val ordinal: Int, val videoId: String)

/** Keep the existing slots, even if removals left gaps. Repeated IDs are distinct occurrences. */
internal fun movedEntries(
    rows: List<Entry>,
    ordinal: Int,
    videoId: String,
    targetIndex: Int,
): List<Entry> {
    val source = rows.indexOfFirst { it.ordinal == ordinal && it.videoId == videoId }
    if (source < 0 || targetIndex !in rows.indices || source == targetIndex) return emptyList()
    val step = if (source < targetIndex) 1 else -1
    return buildList {
        for (i in minOf(source, targetIndex)..maxOf(source, targetIndex)) {
            val id = if (i == targetIndex) videoId else rows[i + step].videoId
            if (rows[i].videoId != id) add(rows[i].copy(videoId = id))
        }
    }
}

internal fun String.safeImageUrl(): String {
    if (length !in 1..LIBRARY_TEXT_LIMIT) return ""
    val uri =
        try {
            URI(this)
        } catch (_: URISyntaxException) {
            return ""
        }
    val host = uri.host ?: return ""
    if (uri.scheme != "https" || uri.rawUserInfo != null || (uri.port != -1 && uri.port != 443))
        return ""
    return if (
        host.endsWith(".ytimg.com") ||
            host.endsWith(".ggpht.com") ||
            host.endsWith(".googleusercontent.com")
    )
        this
    else ""
}

@Entity(primaryKeys = ["term", "at"], indices = [Index("at")])
data class SearchEntry(val term: String, val at: Long)

/** Match the archive reader's UTF-16 limit, including for previously stored pasted text. */
internal fun List<SearchEntry>.storableSearches() =
    filter { it.term.length in 1..LIBRARY_TEXT_LIMIT && '\u0000' !in it.term }

@Entity(indices = [Index("state")])
data class Transfer(
    @PrimaryKey(autoGenerate = true) val jobId: Int = 0,
    val videoId: String,
    val title: String,
    val audioItag: Int,
    val language: String?,
    val videoItag: Int?,
    val state: String = "paused",
    val bytes: Long = 0,
    val total: Long = 0,
    val uri: String? = null,
    val height: Int? = null,
    val audioBitrate: Int? = null,
    val audioLabel: String? = null,
)

@Dao
abstract class Library : WatchHistory {
    @Query("SELECT * FROM Subscription") abstract fun channels(): Flow<List<Subscription>>

    @Query("SELECT * FROM Shelf ORDER BY rowid") abstract fun shelves(): Flow<List<Shelf>>

    @Query(
        """SELECT Clip.*, Bookmark.savedAt FROM Bookmark JOIN Clip ON Clip.id=Bookmark.videoId
        ORDER BY savedAt DESC, videoId"""
    )
    abstract fun saved(): Flow<List<SavedVideo>>

    @Query("SELECT videoId FROM Bookmark ORDER BY savedAt DESC, videoId")
    abstract fun savedIds(): Flow<List<String>>

    @Query("SELECT * FROM Bookmark") abstract suspend fun bookmarks(): List<Bookmark>

    @Upsert abstract suspend fun putBookmarks(rows: List<Bookmark>)

    @Query("DELETE FROM Bookmark WHERE videoId=:id")
    protected abstract suspend fun removeBookmark(id: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM Bookmark WHERE videoId=:id)")
    protected abstract suspend fun isSaved(id: String): Boolean

    @Transaction
    open suspend fun setSaved(
        video: Video,
        saved: Boolean,
        savedAt: Long = System.currentTimeMillis(),
    ): Boolean {
        if (!saved) {
            if (removeBookmark(video.id) != 0) removeUnused(listOf(video.id))
            return false
        }
        if (isSaved(video.id)) return true
        require(VIDEO_ID.matches(video.id) && savedAt in 0..MAX_TIMESTAMP)
        val old = clip(video.id)
        val item = old?.copy(video = old.video.withMissingDetailsFrom(video)) ?: Clip(video)
        if (item != old) updateClips(listOf(item))
        putBookmarks(listOf(Bookmark(video.id, savedAt)))
        return true
    }

    /** Reconcile a link saved during resolution without creating a visit or a new clip. */
    @Transaction
    open suspend fun refreshStoredVideo(video: Video) {
        val old = clip(video.id) ?: return
        val details = video.withMissingDetailsFrom(old.video)
        if (details != old.video) updateClips(listOf(old.copy(video = details)))
    }

    @Query("SELECT videoId FROM UnavailableVideo") abstract fun unavailableIds(): Flow<List<String>>

    @Query("INSERT OR IGNORE INTO UnavailableVideo(videoId) SELECT id FROM Clip WHERE id=:id")
    protected abstract suspend fun markUnavailable(id: String)

    @Query("DELETE FROM UnavailableVideo WHERE videoId=:id")
    protected abstract suspend fun markAvailable(id: String)

    suspend fun setUnavailable(id: String, unavailable: Boolean) {
        if (unavailable) markUnavailable(id) else markAvailable(id)
    }

    @Query(
        "SELECT Clip.*, Entry.ordinal FROM Clip JOIN Entry ON Clip.id=Entry.videoId WHERE shelf=:key ORDER BY ordinal"
    )
    abstract fun playlistFlow(key: String): Flow<List<PlaylistItem>>

    suspend fun playlist(key: String): List<PlaylistItem> = playlistFlow(key).first()

    @Query(
        """SELECT Clip.* FROM Clip JOIN
        (SELECT videoId, MAX(at) AS lastVisit FROM Visit GROUP BY videoId)
        ON Clip.id=videoId ORDER BY lastVisit DESC, videoId LIMIT :limit"""
    )
    abstract fun history(limit: Int): Flow<List<Clip>>

    @Query("SELECT id,position,durationMs FROM Clip WHERE id IN (:ids)")
    abstract fun positions(ids: List<String>): Flow<List<WatchPosition>>

    @Query("SELECT id,position,durationMs FROM Clip WHERE id=:id")
    abstract override suspend fun watchPosition(id: String): WatchPosition?

    @Query("SELECT * FROM Clip WHERE id=:id") abstract suspend fun clip(id: String): Clip?

    @Query("SELECT * FROM Clip") abstract suspend fun clips(): List<Clip>

    @Query("SELECT * FROM Visit") abstract suspend fun visits(): List<Visit>

    @Query("SELECT * FROM SearchEntry WHERE length(term) BETWEEN 1 AND $LIBRARY_TEXT_LIMIT")
    protected abstract suspend fun storedSearches(): List<SearchEntry>

    suspend fun queries() = storedSearches().storableSearches()

    @Query(
        """SELECT term FROM SearchEntry WHERE length(term) BETWEEN 1 AND $LIBRARY_TEXT_LIMIT
        GROUP BY term ORDER BY MAX(at) DESC LIMIT 15"""
    )
    abstract fun recentQueries(): Flow<List<String>>

    @Query("SELECT * FROM Entry ORDER BY shelf,ordinal") abstract suspend fun entries(): List<Entry>

    @Query("SELECT * FROM Subscription") abstract suspend fun subscriptions(): List<Subscription>

    @Query("SELECT * FROM Shelf ORDER BY rowid") abstract suspend fun lists(): List<Shelf>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun addVisits(rows: List<Visit>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertSearches(rows: List<SearchEntry>)

    suspend fun addSearches(rows: List<SearchEntry>) {
        val valid = rows.storableSearches()
        if (valid.isNotEmpty()) insertSearches(valid)
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun subscribe(rows: List<Subscription>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertShelves(rows: List<Shelf>)

    suspend fun addLists(rows: List<Shelf>) {
        require(rows.all(Shelf::valid))
        insertShelves(rows)
    }

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun addEntries(rows: List<Entry>)

    @Insert(onConflict = OnConflictStrategy.IGNORE) abstract suspend fun addClips(rows: List<Clip>)

    @Upsert abstract suspend fun updateClips(rows: List<Clip>)

    @Query("DELETE FROM Subscription WHERE id=:id") abstract suspend fun unsubscribe(id: String)

    @Query("UPDATE Subscription SET avatar=:avatar WHERE id=:id AND avatar<>:avatar")
    protected abstract suspend fun setAvatar(id: String, avatar: String)

    suspend fun updateAvatar(id: String, url: String) {
        val avatar = url.safeImageUrl()
        if (avatar.isNotEmpty()) setAvatar(id, avatar)
    }

    @Query("UPDATE Subscription SET name=:name WHERE id=:id AND name<>:name")
    protected abstract suspend fun setChannelName(id: String, name: String)

    // Publish a single sorted list after refresh. A concurrent unsubscribe must stay removed.
    @Transaction
    open suspend fun updateChannelNames(names: Map<String, String>) {
        for ((id, name) in names) setChannelName(id, name)
    }

    @Query("UPDATE Shelf SET name=:name WHERE `key`=:key AND remoteId=''")
    protected abstract suspend fun updateShelfName(key: String, name: String)

    suspend fun renameShelf(key: String, name: String) {
        val title = name.trim()
        if (title.hasVisibleName() && Shelf(key, title).valid()) updateShelfName(key, title)
    }

    @Query("DELETE FROM Shelf WHERE `key`=:key AND remoteId=''")
    protected abstract suspend fun removeLocalShelf(key: String): Int

    @Query("DELETE FROM Entry WHERE shelf=:key")
    protected abstract suspend fun removeEntries(key: String)

    // Only prune the exact clips just removed. A bookmark, list, visit or resume point
    // independently owns its metadata. Download rows live outside the library.
    @Query(
        """DELETE FROM Clip WHERE id IN (:ids) AND position=0 AND changed=0
        AND id NOT IN (SELECT videoId FROM Entry)
        AND NOT EXISTS (SELECT 1 FROM Visit WHERE videoId=Clip.id)
        AND NOT EXISTS (SELECT 1 FROM Bookmark WHERE videoId=Clip.id)"""
    )
    protected abstract suspend fun removeUnused(ids: List<String>)

    @Query("SELECT DISTINCT videoId FROM Entry WHERE shelf=:key")
    protected abstract suspend fun shelfVideoIds(key: String): List<String>

    @Transaction
    open suspend fun deleteShelf(key: String) {
        if (removeLocalShelf(key) == 0) return
        val ids = shelfVideoIds(key)
        removeEntries(key)
        ids.chunked(500).forEach { removeUnused(it) }
    }

    @Query(
        """SELECT Entry.* FROM Entry JOIN Shelf ON Shelf.`key`=Entry.shelf
        WHERE Entry.shelf=:shelf AND Shelf.remoteId='' ORDER BY ordinal"""
    )
    protected abstract suspend fun localEntries(shelf: String): List<Entry>

    @Update protected abstract suspend fun updateEntries(rows: List<Entry>)

    @Transaction
    open suspend fun moveEntry(
        shelf: String,
        ordinal: Int,
        videoId: String,
        targetIndex: Int,
    ): Boolean {
        val changed = movedEntries(localEntries(shelf), ordinal, videoId, targetIndex)
        if (changed.isEmpty()) return false
        updateEntries(changed)
        return true
    }

    @Query("DELETE FROM Entry WHERE shelf=:shelf AND ordinal=:ordinal AND videoId=:videoId")
    protected abstract suspend fun deleteEntry(shelf: String, ordinal: Int, videoId: String): Int

    @Transaction
    open suspend fun removeEntry(shelf: String, ordinal: Int, videoId: String) {
        if (deleteEntry(shelf, ordinal, videoId) > 0) removeUnused(listOf(videoId))
    }

    @Query(
        """SELECT (SELECT COALESCE(MAX(ordinal),-1)+1 FROM Entry WHERE shelf=:key)
        FROM Shelf WHERE `key`=:key AND remoteId=''"""
    )
    protected abstract suspend fun nextLocalIndex(key: String): Long?

    /** Materialize a complete snapshot or leave the database untouched. */
    @Transaction
    open suspend fun copyPlaylist(shelf: Shelf, videos: List<Video>) {
        require(shelf.remoteId.isEmpty() && shelf.name.hasVisibleName() && videos.isNotEmpty())
        require(nextLocalIndex(shelf.key) == null)
        addLists(listOf(shelf))
        check(nextLocalIndex(shelf.key) == 0L)
        addClips(videos.distinctBy { it.id }.map { Clip(it) })
        addEntries(videos.mapIndexed { index, video -> Entry(shelf.key, index, video.id) })
    }

    @Transaction
    open suspend fun append(shelf: Shelf, video: Video) {
        if (shelf.remoteId.isNotEmpty()) return
        addLists(listOf(shelf))
        val next = nextLocalIndex(shelf.key) ?: return
        addClips(listOf(Clip(video)))
        if (next >= Int.MAX_VALUE) {
            // A sparse imported list can exhaust the ordinal range with very few entries.
            val rows = localEntries(shelf.key)
            removeEntries(shelf.key)
            addEntries(rows.mapIndexed { i, row -> row.copy(ordinal = i) })
            addEntries(listOf(Entry(shelf.key, rows.size, video.id)))
        } else addEntries(listOf(Entry(shelf.key, next.toInt(), video.id)))
    }

    @Transaction
    override suspend fun save(video: Video, position: Long, timestamp: Long, visit: Long?) {
        val old = clip(video.id)
        val current = Resume(timestamp, position.coerceAtLeast(0))
        val merged = old?.let { current join Resume(it.changed, it.position) } ?: current
        val details = old?.let { video.withMissingDetailsFrom(it.video) } ?: video
        val clip = Clip(details, merged.position, merged.timestamp)
        if (clip != old) updateClips(listOf(clip))
        if (visit != null) addVisits(listOf(Visit(video.id, visit)))
    }

    // Same ordering as Resume.join, including a newer seek towards the beginning.
    @Query(
        """UPDATE Clip SET position=MAX(0,:position), changed=:timestamp
        WHERE id=:id AND (changed<:timestamp OR (changed=:timestamp AND position<:position))"""
    )
    abstract override suspend fun savePosition(id: String, position: Long, timestamp: Long)

    @Query("SELECT jobId FROM Transfer WHERE state IN ('queued','running')")
    abstract suspend fun unfinished(): List<Int>

    @Query("SELECT * FROM Transfer ORDER BY jobId DESC")
    abstract fun transfers(): Flow<List<Transfer>>

    @Query("SELECT * FROM Transfer WHERE jobId=:id")
    abstract suspend fun transfer(id: Int): Transfer?

    @Query(
        """SELECT * FROM Transfer WHERE videoId=:videoId AND audioItag=:audioItag
        AND videoItag IS :videoItag ORDER BY jobId DESC"""
    )
    abstract suspend fun variants(videoId: String, audioItag: Int, videoItag: Int?): List<Transfer>

    @Insert abstract suspend fun addTransfer(transfer: Transfer): Long

    @Query(
        """UPDATE Transfer SET height=:height,audioBitrate=:bitrate,audioLabel=:label
        WHERE jobId=:id"""
    )
    abstract suspend fun quality(id: Int, height: Int?, bitrate: Int?, label: String?)

    @Query("UPDATE Transfer SET bytes=:bytes,total=:total WHERE jobId=:id")
    abstract suspend fun progress(id: Int, bytes: Long, total: Long)

    @Query(
        """UPDATE Transfer SET state='queued', uri=NULL,
        bytes=CASE WHEN state='done' THEN 0 ELSE bytes END,
        total=CASE WHEN state='done' THEN 0 ELSE total END
        WHERE jobId=:id AND state IN ('paused','failed','done')"""
    )
    abstract suspend fun queue(id: Int): Int

    @Query("UPDATE Transfer SET state=:state WHERE jobId=:id AND state IN ('queued','running')")
    abstract suspend fun updateActive(id: Int, state: String): Int

    @Query("UPDATE Transfer SET uri=:uri WHERE jobId=:id AND state='running'")
    abstract suspend fun publishing(id: Int, uri: String): Int

    @Query("UPDATE Transfer SET state='done',uri=:uri,bytes=:size,total=:size WHERE jobId=:id")
    abstract suspend fun complete(id: Int, uri: String, size: Long)
}

@Database(
    entities =
        [
            Clip::class,
            Visit::class,
            SearchEntry::class,
            Shelf::class,
            Entry::class,
            Subscription::class,
            ChannelMembership::class,
            Transfer::class,
            Bookmark::class,
            UnavailableVideo::class,
        ],
    version = 4,
    autoMigrations =
        [
            AutoMigration(from = 1, to = 2),
            AutoMigration(from = 2, to = 3),
            AutoMigration(from = 3, to = 4),
        ],
)
abstract class LibraryDb : RoomDatabase() {
    abstract fun library(): Library

    abstract fun groups(): ChannelGroups

    companion object {
        fun create(context: Context, name: String = "library.db") =
            Room.databaseBuilder<LibraryDb>(context, name)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .build()
    }
}
