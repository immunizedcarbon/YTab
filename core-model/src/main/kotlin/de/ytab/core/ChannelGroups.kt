package de.ytab.core

import androidx.room3.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * A group exists precisely while it has members. Removing a subscription also removes its
 * memberships.
 */
@Entity(
    primaryKeys = ["name", "channelId"],
    indices = [Index("channelId")],
    foreignKeys =
        [
            ForeignKey(
                entity = Subscription::class,
                parentColumns = ["id"],
                childColumns = ["channelId"],
                onDelete = ForeignKey.CASCADE,
            )
        ],
)
data class ChannelMembership(val name: String, val channelId: String)

fun Sequence<String>.conflictsWithGroup(previous: String?, title: String): Boolean =
    title != previous && any { it != previous && it.trim().equals(title, ignoreCase = true) }

/** The existing spelling wins. Repeated imports only add missing memberships. */
internal fun mergeMemberships(
    existing: Collection<String>,
    incoming: Map<String, Set<String>>,
    subscribed: Set<String>,
): List<ChannelMembership> {
    val names = sortedMapOf<String, String>(String.CASE_INSENSITIVE_ORDER)
    existing.forEach { names[it] = it }
    return buildSet {
        for ((raw, ids) in incoming) {
            val name = raw.trim()
            if (!name.hasVisibleName()) continue
            for (id in ids) if (id in subscribed)
                add(ChannelMembership(names.getOrPut(name) { name }, id))
        }
    }
        .toList()
}

private fun List<ChannelMembership>.byGroup(): Map<String, Set<String>> =
    groupBy({ it.name }, { it.channelId }).mapValues { it.value.toSet() }

@Dao
abstract class ChannelGroups {
    @Query("SELECT * FROM ChannelMembership ORDER BY name, channelId")
    protected abstract fun observeRows(): Flow<List<ChannelMembership>>

    fun observe() = observeRows().map { it.byGroup() }

    @Query("SELECT * FROM ChannelMembership ORDER BY name, channelId")
    protected abstract suspend fun rows(): List<ChannelMembership>

    suspend fun snapshot() = rows().byGroup()

    @Query("SELECT channelId FROM ChannelMembership WHERE name=:name")
    abstract suspend fun members(name: String): List<String>

    @Query("SELECT DISTINCT name FROM ChannelMembership")
    protected abstract suspend fun names(): List<String>

    @Query("SELECT id FROM Subscription")
    protected abstract suspend fun subscriptions(): List<String>

    @Query("DELETE FROM ChannelMembership WHERE name=:name")
    protected abstract suspend fun remove(name: String)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insert(rows: List<ChannelMembership>)

    @Transaction
    open suspend fun merge(groups: Map<String, Set<String>>) {
        if (groups.isEmpty()) return
        val additions = mergeMemberships(names(), groups, subscriptions().toHashSet())
        if (additions.isNotEmpty()) insert(additions)
    }

    /**
     * A null name explicitly deletes the group. Reject stale selections before changing any rows.
     */
    @Transaction
    open suspend fun edit(previous: String?, name: String?, channels: Set<String>): Boolean {
        val title = name?.trim()
        val taken = names()
        if (previous != null && previous !in taken) return false
        if (title == null && previous == null) return false
        if (
            title != null &&
                (!title.hasVisibleName() ||
                    channels.isEmpty() ||
                    taken.asSequence().conflictsWithGroup(previous, title) ||
                    !subscriptions().toHashSet().containsAll(channels))
        )
            return false
        if (previous != null) remove(previous)
        if (title != null) insert(channels.map { ChannelMembership(title, it) })
        return true
    }
}
