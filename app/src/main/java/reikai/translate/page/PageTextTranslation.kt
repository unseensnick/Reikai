package reikai.translate.page

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.novel.translate.ChapterTranslationService
import reikai.novel.translate.ChapterTranslator
import reikai.novel.translate.SeriesTranslationSettings
import reikai.novel.translate.TranslatedChapter
import reikai.novel.translate.TranslationCaller
import reikai.novel.translate.TranslationPlanning
import reikai.novel.translate.TranslationStatus

/** A page's regions with their translations as lettering, and how the page's text was answered. */
data class TranslatedPage(val regions: List<PageRegion>, val status: TranslationStatus)

/**
 * Translates a manga page's lettering through the jobs, cache and storage folder novel chapters use, planned by the
 * same rules, so a page's lines are paid for once and outlive a reinstall. A page is one job of its chapter, its
 * lines in reading order the units, so a line repeated on a later page is already answered. A page is translated,
 * never polished: the series' own rewrite prompt gives way to the global one, as for a novel whose switch is off.
 */
@Inject
@SingleIn(AppScope::class)
class PageTextTranslation(
    private val planning: TranslationPlanning,
    private val seriesSettings: SeriesTranslationSettings,
    private val translator: ChapterTranslator,
) {

    /** [regions] of a page of [chapter], read as text in [from], translated as far as [mayTranslate] allows. */
    suspend fun translate(
        chapter: TranslatedChapter,
        regions: List<PageRegion>,
        from: String,
        mayTranslate: Boolean,
        wanted: () -> Boolean,
    ): TranslatedPage {
        fun original(status: TranslationStatus) = TranslatedPage(regions, status)
        val global = planning.global()
        if (!global.isOn) return original(TranslationStatus.Off)
        val selected = global.engine
            ?: return original(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        val to = planning.target()
        val units = regions.map { it.original }.filter { it.isNotBlank() }.distinct()
        if (units.isEmpty() || ChapterTranslationService.sameLanguage(from, to)) return original(TranslationStatus.Off)
        TranslationPlanning.notReady(selected.engine, from, to)?.let { return original(it) }
        val own = seriesSettings.of(chapter.series)
        val prompt = TranslationPlanning.prompt(global, own?.promptId, ownOn = false)
        val spec = planning.spec(global, selected, chapter, units, from, to, own, prompt, rewrite = false)
        val result = translator.translate(spec, TranslationCaller(mayTranslate, wanted))
        val status = TranslationPlanning.statusOf(result, from, to, rewrite = false)
        if (!TranslationPlanning.shows(result)) return original(status)
        val lettered = regions.map { region ->
            result.translations[region.original]?.takeIf { it.isNotBlank() }?.let { region.copy(lettering = it) }
                ?: region
        }
        return TranslatedPage(lettered, status)
    }
}
