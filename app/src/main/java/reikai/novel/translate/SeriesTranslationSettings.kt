package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository

/** A series' own translation settings, for either content type, so every rule that reads them asks one place. */
@Inject
@SingleIn(AppScope::class)
class SeriesTranslationSettings(private val settings: EntryTranslationSettingsRepository) {

    suspend fun of(series: EntryId): EntryTranslationSettings? =
        settings.settingsOf(series.storedType, listOf(series.rawId))[series.rawId]
}
