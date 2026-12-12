package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import reikai.domain.db.Transactions
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository
import java.util.concurrent.ConcurrentHashMap

/**
 * A series' own translation settings, for either content type, so every rule that reads them asks one place. Its
 * epochs are kept in its storage folder too, the copy that outlives Clear database or a reinstall beside the files
 * they key. The two are matched up key by key, the folder's epoch winning, except while the database marks the folder
 * behind: from before the database's epochs change until the folder holds them, so a crash or a failed folder write
 * between the two never lets an older epoch in the folder win back.
 */
@Inject
@SingleIn(AppScope::class)
class SeriesTranslationSettings(
    private val settings: EntryTranslationSettingsRepository,
    private val files: TranslationFiles,
    private val transactions: Transactions,
) {
    // Series whose folder copy was read and matched this run; one that could not be read is asked again next time
    private val synced = ConcurrentHashMap.newKeySet<EntryId>()

    /** A series whose settings a restore filled, which an open reader translates again for. */
    val restored: SharedFlow<EntryId>
        field = MutableSharedFlow<EntryId>(extraBufferCapacity = CHANGES_BUFFER)

    /** The settings as the database holds them, for a reader that needs no epoch. */
    suspend fun of(series: EntryId): EntryTranslationSettings? =
        settings.settingsOf(series.storedType, listOf(series.rawId))[series.rawId]

    /**
     * [of], once its epochs and [owner]'s folder copy have been matched up this run, for whatever keys a unit or a page,
     * with the [stamp] taken as they were read; [Matched.FolderUnreadable] while that copy cannot be read, since its
     * epochs may differ from the database's.
     */
    suspend fun matched(owner: TranslatedSeries, stamp: () -> Long): Matched {
        val series = owner.series
        // By what the sync read, never [synced] again, which a restore meanwhile may have emptied
        if (series !in synced && !sync(owner, change = null).read) return Matched.FolderUnreadable
        // Under the writer a renewal takes, so the stamp is ordered with the epochs it reads: one taken before a
        // renewal's read the old ones
        return transactions.run {
            val taken = stamp()
            Matched.Read(of(series), taken)
        }
    }

    sealed interface Matched {
        data class Read(val settings: EntryTranslationSettings?, val stamp: Long) : Matched

        data object FolderUnreadable : Matched
    }

    /**
     * A new epoch for [owner], so every unit of it misses, [renewed] told while the database's writer is still held;
     * true once its folder holds it too.
     */
    suspend fun renewEpoch(owner: TranslatedSeries, renewed: () -> () -> Unit): Boolean = renewing(owner, renewed) {
        val _ = settings.renewEpoch(owner.series.storedType, owner.series.rawId)
    }

    /**
     * A new epoch for each of [owner]'s chapters at [urls], so every unit of theirs misses, [renewed] told while the
     * database's writer is still held; true once its folder holds them too.
     */
    suspend fun renewChapterEpochs(
        owner: TranslatedSeries,
        urls: Collection<String>,
        renewed: () -> () -> Unit,
    ): Boolean = renewing(owner, renewed) {
        settings.renewChapterEpochs(owner.series.storedType, owner.series.rawId, urls)
    }

    // [renewed] answers how to take the renewal back, done when the transaction fails: nothing renews inside another
    // transaction, so a rollback always reaches here as a throw
    private suspend fun renewing(
        owner: TranslatedSeries,
        renewed: () -> () -> Unit,
        change: suspend () -> Unit,
    ): Boolean {
        var undo: (() -> Unit)? = null
        try {
            return sync(owner) {
                change()
                undo = renewed()
            }.held
        } catch (e: Throwable) {
            undo?.invoke()
            throw e
        }
    }

    /**
     * Fills what [owner] has not set from a backup's [restored] settings, in the database alone and with the folder not
     * marked behind, so the next read matches them up key by key and the folder's epochs, which its files are keyed by,
     * win over a backup's older ones.
     */
    suspend fun restore(owner: TranslatedSeries, restored: EntryTranslationSettings) {
        val type = owner.series.storedType
        // While the folder is marked behind the database's epochs win, and a backup's filling a key the database lacks
        // would beat the folder's, which the files are keyed by; the folder fills those at the next read
        val filled = if (settings.isFolderBehind(type, owner.series.rawId)) {
            restored.copy(epoch = null, chapterEpochs = emptyMap())
        } else {
            restored
        }
        settings.restore(type, owner.series.rawId, filled)
        synced -= owner.series
        this.restored.emit(owner.series)
    }

    // Under the folder's lock: the two copies matched up, then [change] made to the database with the folder marked
    // behind, then the folder written; the mark is cleared only once the folder holds what the database does. The
    // database's writer is taken before the lock, the one order every caller takes them in, or two wait on each other
    private suspend fun sync(owner: TranslatedSeries, change: (suspend () -> Unit)?): Synced = transactions.run {
        val series = owner.series
        val type = series.storedType
        var owed = false
        var read = false
        var held = false
        val written: suspend () -> Unit = {
            held = true
            if (owed) settings.setFolderBehind(type, series.rawId, false)
        }
        files.updateEpochs(owner, written) { kept ->
            if (kept != null) {
                val held = epochsOf(series)
                owed = settings.isFolderBehind(type, series.rawId)
                val matched = if (owed) held over kept else kept over held
                if (matched != held) settings.setEpochs(type, series.rawId, matched.epoch, matched.chapters)
                synced += series
                read = true
            }
            if (change != null) {
                settings.setFolderBehind(type, series.rawId, true)
                owed = true
                change()
            }
            if (kept == null) null else epochsOf(series)
        }
        Synced(read, held)
    }

    /** Whether a sync could read the folder's copy, and whether the folder then held what the database does. */
    private class Synced(val read: Boolean, val held: Boolean)

    // This side's epoch and chapter epochs where it has them, [other]'s where it has none
    private infix fun SeriesEpochs.over(other: SeriesEpochs) = SeriesEpochs(
        epoch ?: other.epoch,
        other.chapters + chapters,
    )

    private suspend fun epochsOf(series: EntryId): SeriesEpochs =
        of(series).let { SeriesEpochs(it?.epoch, it?.chapterEpochs.orEmpty()) }

    private companion object {
        // Listeners only redraw, so a burst past the buffer loses nothing they need
        const val CHANGES_BUFFER = 64
    }
}
