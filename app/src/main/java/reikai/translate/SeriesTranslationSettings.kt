package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository
import java.util.concurrent.ConcurrentHashMap

/**
 * A series' own translation settings, for either content type, so every rule that reads them asks one place. Its
 * epochs are kept in its storage folder too, the copy that outlives Clear database or a reinstall beside the files
 * they key: the database is filled from that copy while it holds none of the series' epochs, and the copy from the
 * database while the folder keeps none.
 */
@Inject
@SingleIn(AppScope::class)
class SeriesTranslationSettings(
    private val settings: EntryTranslationSettingsRepository,
    private val files: TranslationFiles,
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
        if (series !in synced) {
            files.updateEpochs(owner) { kept ->
                if (kept == null) return@updateEpochs null
                synced += series
                fill(series, kept)
                epochsOf(series).takeIf { kept == SeriesEpochs() }
            }
        }
        return of(series)
    }

    /** A new epoch for [owner], so every unit of it misses. */
    suspend fun renewEpoch(owner: TranslatedSeries) = keepingEpochs(owner) {
        val _ = settings.renewEpoch(owner.series.storedType, owner.series.rawId)
    }

    /** A new epoch for each of [owner]'s chapters at [urls], so every unit of theirs misses. */
    suspend fun renewChapterEpochs(owner: TranslatedSeries, urls: Collection<String>) = keepingEpochs(owner) {
        settings.renewChapterEpochs(owner.series.storedType, owner.series.rawId, urls)
    }

    /** Fills what [owner] has not set from a backup's [restored] settings. */
    suspend fun restore(owner: TranslatedSeries, restored: EntryTranslationSettings) {
        keepingEpochs(owner) { settings.restore(owner.series.storedType, owner.series.rawId, restored) }
        this.restored.tryEmit(owner.series)
    }

    // Under the folder's lock, the folder's epochs read in first, so a write never drops one only the folder held
    private suspend fun keepingEpochs(owner: TranslatedSeries, change: suspend () -> Unit) {
        files.updateEpochs(owner) { kept ->
            kept?.let { fill(owner.series, it) }
            change()
            epochsOf(owner.series)
        }
    }

    // The database takes the folder's epochs only while it holds none of the series' own
    private suspend fun fill(series: EntryId, kept: SeriesEpochs) {
        if (kept == SeriesEpochs() || epochsOf(series) != SeriesEpochs()) return
        settings.restore(
            series.storedType,
            series.rawId,
            EntryTranslationSettings(epoch = kept.epoch, chapterEpochs = kept.chapters),
        )
    }

    private suspend fun epochsOf(series: EntryId): SeriesEpochs =
        of(series).let { SeriesEpochs(it?.epoch, it?.chapterEpochs.orEmpty()) }

    private companion object {
        // Listeners only redraw, so a burst past the buffer loses nothing they need
        const val CHANGES_BUFFER = 64
    }
}
