package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import reikai.domain.db.Transactions
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.EntryTranslationSettingsRepository.Companion.RETIRED

/**
 * A series' own translation settings, for either content type, so every rule that reads them asks one place. Answers
 * are keyed by what was sent, so a plan reads no epoch; the epochs the database and the storage folder still hold
 * only find answers keyed before that ([legacyEpochs]), and nothing writes them but a restore and a retirement.
 */
@Inject
@SingleIn(AppScope::class)
class SeriesTranslationSettings(
    private val settings: EntryTranslationSettingsRepository,
    private val files: TranslationFiles,
    private val transactions: Transactions,
) {
    /** A series whose settings a restore or a carry filled, once committed, which an open reader translates again for. */
    val restored: Flow<EntryId> = settings.restored.map { (type, id) -> EntryId.of(type, id) }

    /** The settings as the database holds them. */
    suspend fun of(series: EntryId): EntryTranslationSettings? =
        settings.settingsOf(series.storedType, listOf(series.rawId))[series.rawId]

    /**
     * What a plan of [owner] reads, the [stamp] taken first, so a forget after it ends everything the plan keeps;
     * [Matched.FolderUnreadable] while the folder's old epochs cannot be read ([legacyEpochs]).
     */
    suspend fun matched(owner: TranslatedSeries, stamp: suspend () -> Long): Matched {
        val taken = stamp()
        val legacy = legacyEpochs(owner) ?: return Matched.FolderUnreadable
        return Matched.Read(of(owner.series), taken, legacy)
    }

    sealed interface Matched {
        data class Read(val settings: EntryTranslationSettings?, val stamp: Long, val legacy: SeriesEpochs) : Matched

        data object FolderUnreadable : Matched
    }

    /**
     * The epochs [owner]'s answers were keyed under before keys were made from what is sent, as a plan matched the two
     * copies then: the folder's, unless the database marks it behind; null while the folder's copy cannot be read,
     * since what was paid for under it cannot be told. A retired epoch ([RETIRED]) is left out, and with it the lookup.
     */
    suspend fun legacyEpochs(owner: TranslatedSeries): SeriesEpochs? {
        val series = owner.series
        val kept = files.readEpochs(owner) ?: return null
        val own = of(series)
        val held = SeriesEpochs(own?.epoch, own?.chapterEpochs.orEmpty())
        val matched = if (settings.isFolderBehind(series.storedType, series.rawId)) held over kept else kept over held
        // The database owns where a moved chapter was keyed; nothing clears an address, so the folder's copy fills one the
        // database lost, while its old epoch speaks only for a chapter the database has no row of, as a retirement is the
        // database's alone
        val rows = held.chapters.keys + own?.chapterKeyedAs.orEmpty().keys + own?.chapterKeyedEpochs.orEmpty().keys
        val keyedAs = kept.keyedAs + own?.chapterKeyedAs.orEmpty()
        val keyedEpochs = own?.chapterKeyedEpochs.orEmpty() + kept.keyedEpochs.filterKeys { it !in rows }
        // A retirement is the database's alone, so it wins over the folder's copy
        if (held.epoch == RETIRED) return SeriesEpochs(RETIRED, keyedAs = keyedAs, keyedEpochs = keyedEpochs)
        return matched.copy(
            chapters = matched.chapters + held.chapters.filterValues { it == RETIRED },
            keyedAs = keyedAs,
            keyedEpochs = keyedEpochs,
        )
    }

    /**
     * Ends the lookup of [owner]'s answers keyed before keys were made from what is sent, the whole series' when [urls]
     * is null: Translate again and Delete translation, where only the cache may still hold such an answer.
     */
    suspend fun retire(series: EntryId, urls: Collection<String>?) =
        settings.retireEpochs(series.storedType, series.rawId, urls)

    /**
     * Fills what [owner] has not set from a backup's [restored] settings. Its epochs come back only for a series with
     * no database row here, and only where the folder keeps nothing of it, or keeps files with no epochs of its own
     * while the backup's [folderBehind] says its epochs were newer than its folder's (a renewal the folder never took),
     * then marked behind so [legacyEpochs] reads them over the folder's. A folder's own epochs always win: they key
     * what it keeps, and epochs are random, so a backup's cannot be told newer.
     */
    suspend fun restore(owner: TranslatedSeries, restored: EntryTranslationSettings, folderBehind: Boolean) {
        val type = owner.series.storedType
        val id = owner.series.rawId
        transactions.run {
            val fillsEpochs = of(owner.series) == null && when (files.keepsSeries(owner)) {
                KeptSeries.NOTHING -> true
                KeptSeries.NO_EPOCHS -> folderBehind
                KeptSeries.EPOCHS, KeptSeries.UNKNOWN -> false
            }
            settings.restore(
                type,
                id,
                if (fillsEpochs) restored else restored.copy(epoch = null, chapterEpochs = emptyMap()),
            )
            if (fillsEpochs && folderBehind) settings.setFolderBehind(type, id, true)
        }
    }

    // This side's epoch and chapter epochs where it has them, [other]'s where it has none
    private infix fun SeriesEpochs.over(other: SeriesEpochs) = SeriesEpochs(
        epoch ?: other.epoch,
        other.chapters + chapters,
    )

    companion object {
        /**
         * The epoch [chapterUrl]'s answers were keyed under in [epochs], as a plan built it then; null where its lookup
         * was retired.
         */
        fun legacyEpochOf(epochs: SeriesEpochs, chapterUrl: String): String? {
            // A chapter a local move carried in keeps the epoch it was keyed under where it came from, whatever its new
            // series' own; a retirement since marks that one too
            epochs.keyedEpochs[chapterUrl]?.let { return it.takeIf { epoch -> epoch != RETIRED } }
            if (epochs.epoch == RETIRED) return null
            return EntryTranslationSettingsRepository.legacyEpochOf(epochs.epoch, epochs.chapters[chapterUrl])
        }
    }
}
