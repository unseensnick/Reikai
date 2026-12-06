package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.EntryId
import reikai.domain.translate.NovelTranslationSettings
import reikai.domain.translate.NovelTranslationSettingsRepository

/**
 * A series' own translation settings, for either content type, so every rule that reads them asks one place. A
 * manga keeps none yet: it follows the global settings until manga gets its own settings row.
 */
@Inject
@SingleIn(AppScope::class)
class SeriesTranslationSettings(private val novels: NovelTranslationSettingsRepository) {

    suspend fun of(series: EntryId): NovelTranslationSettings? = when (series) {
        is EntryId.Novel -> novels.settingsOf(listOf(series.rawId))[series.rawId]
        is EntryId.Manga -> null
    }
}
