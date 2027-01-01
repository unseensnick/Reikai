package reikai.domain.chapter

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.domain.library.includes
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

internal enum class RecoveryAlert { UNAVAILABLE, DISPUTED, REPAIRED }

internal enum class RecoveryLevel { INHERIT, QUIET, BALANCED, INFORMATIVE, CUSTOM }

internal data class RecoveryChoices(
    val level: RecoveryLevel,
    val custom: Set<RecoveryAlert> = balanced,
    val retention: Int = DEFAULT_DAYS,
    val review: Boolean = false,
) : java.io.Serializable {
    fun alerts(): Set<RecoveryAlert> = when (level) {
        RecoveryLevel.INHERIT -> error("Resolve the title override before posting")
        RecoveryLevel.QUIET -> emptySet()
        RecoveryLevel.BALANCED -> balanced
        RecoveryLevel.INFORMATIVE -> RecoveryAlert.entries.toSet()
        RecoveryLevel.CUSTOM -> custom
    }

    fun encode() = buildSet {
        add(level.name)
        custom.forEach { add(it.name) }
    }

    companion object {
        const val DEFAULT_DAYS = 30
        val presets = listOf(0, 7, DEFAULT_DAYS, 90)
        private val balanced = setOf(RecoveryAlert.UNAVAILABLE, RecoveryAlert.DISPUTED)

        fun decode(value: Set<String>, scoped: Boolean): RecoveryChoices {
            val fallback = if (scoped) RecoveryLevel.INHERIT else RecoveryLevel.BALANCED
            val level = RecoveryLevel.entries.singleOrNull { it.name in value } ?: return RecoveryChoices(fallback)
            if (!scoped && level == RecoveryLevel.INHERIT) return RecoveryChoices(fallback)
            return RecoveryChoices(level, RecoveryAlert.entries.filterTo(mutableSetOf()) { it.name in value })
        }
    }
}

/**
 * A chapter whose link changed while it could not be moved, such as with the card out: [id], kept since [at] after
 * [moves] moves, waits while [standIn] is listed in its place. Recorded, since nothing in the two rows says so later
 * and a file saved under the name they share is the waiting one's: a download for the stand-in takes another name.
 */
internal data class HeldMove(val at: Long, val id: Long, val moves: Long, val standIn: Long) {

    fun encode() = "$at:$id:$moves:$standIn"

    companion object {
        fun decode(value: String): HeldMove? {
            val parts = value.split(':').map { it.toLongOrNull() ?: return null }
            if (parts.size != 4) return null
            return HeldMove(parts[0], parts[1], parts[2], parts[3])
        }
    }
}

@Inject
@SingleIn(AppScope::class)
class RecoveryPreferences(private val store: PreferenceStore) {
    private val retention = store.getInt("chapter_recovery_days", RecoveryChoices.DEFAULT_DAYS)
    private val review = store.getBoolean("chapter_recovery_review_moves", false)
    private val global = store.getStringSet("chapter_recovery_alerts")

    // An entry id only identifies the same title in this database. Never restore it into another library.
    private fun overrideFor(entry: EntryId) = store.getStringSet(
        Preference.appStateKey("$ALERTS${entry.storedType}_${entry.rawId}"),
    )

    private fun heldMoves(type: StoredType, owner: Long) = store.getStringSet(
        Preference.appStateKey("$HOLDS${type}_$owner"),
    )

    internal fun held(type: StoredType, owner: Long): List<HeldMove> =
        heldMoves(type, owner).get().mapNotNull(HeldMove::decode)

    /** Chapters in [settled] wait no longer, and [waiting] do from now on. */
    internal fun hold(type: StoredType, owner: Long, settled: Set<Long>, waiting: List<HeldMove>) {
        val before = held(type, owner)
        val after = before.filterNot { it.id in settled } + waiting
        if (after == before) return
        val preference = heldMoves(type, owner)
        if (after.isEmpty()) preference.delete() else preference.set(after.mapTo(hashSetOf()) { it.encode() })
    }

    /**
     * Drops what is kept for titles of [type] that [stored] does not answer: the database gives a deleted title's id to
     * the next one added, which would take its choices over.
     */
    internal suspend fun forgetDeleted(type: StoredType, stored: suspend (List<Long>) -> Collection<Long>) {
        val prefixes = listOf(ALERTS, HOLDS).map { Preference.appStateKey("$it${type}_") }
        val ids = store.getAll().keys.mapNotNull { key ->
            prefixes.firstOrNull(key::startsWith)?.let { key.removePrefix(it).toLongOrNull() }
        }.distinct()
        if (ids.isEmpty()) return
        (ids - stored(ids).toSet()).forEach { id -> prefixes.forEach { store.getStringSet("$it$id").delete() } }
    }

    internal fun days() = retention.get().takeIf { it in RecoveryChoices.presets } ?: RecoveryChoices.DEFAULT_DAYS

    internal fun reviewMoves() = review.get()

    internal fun read(entry: EntryId?): RecoveryChoices = if (entry == null) {
        RecoveryChoices.decode(global.get(), scoped = false).copy(retention = days(), review = reviewMoves())
    } else {
        RecoveryChoices.decode(overrideFor(entry).get(), scoped = true)
    }

    internal fun alerts(entry: EntryId, incognito: Boolean, shown: ContentType): Set<RecoveryAlert> {
        if (incognito || !shown.includes(entry.contentType)) return emptySet()
        val selection = read(entry)
        return if (selection.level == RecoveryLevel.INHERIT) {
            RecoveryChoices.decode(global.get(), scoped = false).alerts()
        } else {
            selection.alerts()
        }
    }

    internal fun save(entry: EntryId?, choices: RecoveryChoices) {
        when {
            entry == null -> {
                require(choices.level != RecoveryLevel.INHERIT && choices.retention in RecoveryChoices.presets)
                global.set(choices.encode())
                retention.set(choices.retention)
                review.set(choices.review)
            }
            choices.level == RecoveryLevel.INHERIT -> overrideFor(entry).delete()
            else -> overrideFor(entry).set(choices.encode())
        }
    }

    private companion object {
        const val ALERTS = "chapter_recovery_alerts_"
        const val HOLDS = "chapter_review_holds_"
    }
}
