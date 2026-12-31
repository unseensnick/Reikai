package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import reikai.data.translate.FilePlace
import reikai.data.translate.TranslationFileBindings
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.novel.local.LocalNovelSource
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.source.local.LocalSource
import java.util.UUID

/**
 * Keeps, in each series' translations folder, which files belong to the chapter at which link, for a database that does
 * not know: after a reinstall, Clear database, or on a second device. A chapter's files never move when its link changes,
 * so without this only the database could tell. Lists are read for chapters new to the database alone.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationLinks(
    private val files: TranslationFolder,
    private val bindings: TranslationFileBindings,
    private val due: TranslationLinksDue,
) {
    /** [change], which adds, removes or relinks chapters of [owner], then what it means for whose files are whose. */
    suspend fun <T> around(type: StoredType, owner: Long, change: suspend () -> T): T {
        val series = seriesOf(type, owner) ?: return change()
        if (files.isKept(series) == false) return change()
        val rows = bindings.places(type, owner)
        val newest = rows.maxOfOrNull { it.id } ?: 0
        // Kept until it is done, so one a kill cuts off is taken up at the next start, or here
        val after = due.add(series.series, newest)
        val before = rows.filter { it.id <= after }
        return try {
            change()
        } finally {
            withContext(NonCancellable) { settle(series, before, late = after < newest) }
        }
    }

    /** Settles what is due: cut off by a kill, unreadable at the time, or in a folder made since. */
    suspend fun resume() {
        due.addOnce { bindings.owners().map { (type, owner) -> entryOf(type, owner) } }
        due.all().forEach { (entry, after) ->
            val series = seriesOf(entry.storedType, entry.rawId)
            if (series == null || files.isKept(series) == false) {
                due.remove(entry)
            } else {
                settle(series, bindings.places(entry.storedType, entry.rawId).filter { it.id <= after }, late = true)
            }
        }
    }

    private suspend fun settle(series: TranslatedSeries, before: List<FilePlace>, late: Boolean) {
        // Never the change's own failure: what is not settled now stays due
        val _ = runCatchingCancellable {
            val type = series.series.storedType
            val owner = series.series.rawId
            val listed = files.readLinks(series, due.device) ?: return
            val held = before.mapTo(HashSet()) { it.id }
            val (known, new) = bindings.places(type, owner).partition { it.id in held }
            val created = new.filter { it.live }
            if (created.isNotEmpty() && listed.current.isNotEmpty()) {
                val asked =
                    created.mapNotNullTo(HashSet()) { it.at } + if (late) created.map { it.url } else emptyList()
                val empty = if (asked.isEmpty()) emptySet() else files.untranslatedAddresses(series, asked)
                val moves = addressesToTake(created, known, listed, late, empty::contains) {
                    "r:" + UUID.randomUUID().toString().replace("-", "")
                }
                if (moves.isNotEmpty()) bindings.adopt(type, owner, moves)
            }
            val after = bindings.places(type, owner)
            val told = files.keepLinks(series, due.device, System.currentTimeMillis()) {
                linksToKeep(before, after, it)
            }
            if (told) due.remove(series.series)
        }
    }

    // Null for a local series, whose files move with its chapters
    private suspend fun seriesOf(type: StoredType, owner: Long): TranslatedSeries? {
        val (source, url) = bindings.series(type, owner) ?: return null
        return TranslatedSeries(entryOf(type, owner), source, url)
            .takeIf { source != LocalSource.ID.toString() && source != LocalNovelSource.ID }
    }

    private fun entryOf(type: StoredType, owner: Long): EntryId = when (type) {
        StoredType.MANGA -> EntryId.Manga(owner)
        StoredType.NOVELS -> EntryId.Novel(owner)
    }
}

/** [change] as [TranslationLinks.around] takes it, or alone where a caller keeps no lists. */
suspend fun <T> (() -> TranslationLinks)?.around(type: StoredType, owner: Long, change: suspend () -> T): T =
    if (this == null) change() else invoke().around(type, owner, change)

/** The series whose lists are still to be settled, each with the newest chapter row that was there before. */
@Inject
@SingleIn(AppScope::class)
class TranslationLinksDue(store: PreferenceStore) {
    private val held = store.getStringSet(Preference.appStateKey("translation_links_due"))
    private val begun = store.getBoolean(Preference.appStateKey("translation_links_begun"), false)
    private val id = store.getString(Preference.appStateKey("translation_links_device"), "")

    /** What names this install's lists. Never backed up, or two devices would write one file. */
    val device: String
        get() = synchronized(this) { id.get().ifEmpty { UUID.randomUUID().toString().also(id::set) } }

    /** What [entry] is now due after: [after], or an earlier one still held, as the rows since are still to be looked at. */
    fun add(entry: EntryId, after: Long = Long.MAX_VALUE): Long = synchronized(this) {
        val now = all()
        minOf(after, now[entry] ?: Long.MAX_VALUE).also { held.set(encode(now + (entry to it))) }
    }

    fun remove(entry: EntryId) = synchronized(this) { held.set(encode(all() - entry)) }

    fun all(): Map<EntryId, Long> = held.get().mapNotNull { row ->
        val (type, owner, after) = row.split(':').takeIf { it.size == 3 } ?: return@mapNotNull null
        val id = owner.toLongOrNull() ?: return@mapNotNull null
        val entry = if (type == StoredType.MANGA.name) EntryId.Manga(id) else EntryId.Novel(id)
        entry to (after.toLongOrNull() ?: return@mapNotNull null)
    }.toMap()

    /** The series an earlier version already bound files in, once. */
    suspend fun addOnce(entries: suspend () -> List<EntryId>) {
        if (begun.get()) return
        entries().forEach { add(it) }
        begun.set(true)
    }

    private fun encode(rows: Map<EntryId, Long>) =
        rows.mapTo(HashSet()) { (entry, after) -> "${entry.storedType.name}:${entry.rawId}:$after" }
}
