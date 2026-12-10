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

    /** [of], once its epochs and [owner]'s folder copy have been matched up this run. */
    suspend fun of(owner: TranslatedSeries): EntryTranslationSettings? {
        val series = owner.series
        if (series !in synced) sync(owner, change = null)
        return of(series)
    }

    /** A new epoch for [owner], so every unit of it misses. */
    suspend fun renewEpoch(owner: TranslatedSeries) = sync(owner) {
        val _ = settings.renewEpoch(owner.series.storedType, owner.series.rawId)
    }

    /** A new epoch for each of [owner]'s chapters at [urls], so every unit of theirs misses. */
    suspend fun renewChapterEpochs(owner: TranslatedSeries, urls: Collection<String>) = sync(owner) {
        settings.renewChapterEpochs(owner.series.storedType, owner.series.rawId, urls)
    }

    /** Fills what [owner] has not set from a backup's [restored] settings. */
    suspend fun restore(owner: TranslatedSeries, restored: EntryTranslationSettings) {
        sync(owner) { settings.restore(owner.series.storedType, owner.series.rawId, restored) }
        this.restored.tryEmit(owner.series)
    }

    // Under the folder's lock: the two copies matched up, then [change] made to the database with the folder marked
    // behind, then the folder written; the mark is cleared only once the folder holds what the database does. The
    // database's writer is taken before the lock, as a backup restore takes them, or the two wait on each other
    private suspend fun sync(owner: TranslatedSeries, change: (suspend () -> Unit)?) = transactions.run {
        val series = owner.series
        val type = series.storedType
        var owed = false
        files.updateEpochs(owner, written = { if (owed) settings.setFolderBehind(type, series.rawId, false) }) { kept ->
            if (kept != null) {
                val held = epochsOf(series)
                owed = settings.isFolderBehind(type, series.rawId)
                val matched = if (owed) held over kept else kept over held
                if (matched != held) settings.setEpochs(type, series.rawId, matched.epoch, matched.chapters)
                synced += series
            }
            if (change != null) {
                settings.setFolderBehind(type, series.rawId, true)
                owed = true
                change()
            }
            if (kept == null) null else epochsOf(series)
        }
    }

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
