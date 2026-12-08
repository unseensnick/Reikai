package reikai.translate.page

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.TranslationPrompt
import reikai.novel.translate.ChapterTranslationResult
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
 * Translates a manga page's lettering, or rewrites a cleaned page's English, through the jobs, cache and storage folder
 * novel chapters use, planned by the same rules, so a page's lines are paid for once and outlive a reinstall. A page is
 * one job of its chapter, its lines in reading order the units, so a line repeated on a later page is already answered.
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
        val global = planning.global()
        if (!global.isOn) return TranslatedPage(regions, TranslationStatus.Off)
        if (global.engine == null) {
            return TranslatedPage(regions, TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        }
        val to = planning.target()
        if (ChapterTranslationService.sameLanguage(from, to)) return TranslatedPage(regions, TranslationStatus.Off)
        val own = seriesSettings.of(chapter.series)
        val prompt = TranslationPlanning.prompt(global, own?.promptId)
        return job(global, own, chapter, regions, PageRegion::original, from, to, prompt, false, mayTranslate, wanted)
    }

    /**
     * A cleaned page's [regions], their English already in [to], rewritten by [prompt] (Improve English), keeping the
     * names set to be kept, as far as [mayTranslate] allows.
     */
    suspend fun rewrite(
        chapter: TranslatedChapter,
        regions: List<PageRegion>,
        to: String,
        prompt: TranslationPrompt,
        mayTranslate: Boolean,
        wanted: () -> Boolean,
    ): TranslatedPage {
        val own = seriesSettings.of(chapter.series)
        val global = planning.global()
        return job(global, own, chapter, regions, PageRegion::lettering, to, to, prompt, true, mayTranslate, wanted)
    }

    /** [chapter]'s name translated from [from] into [to] as far as [mayTranslate] allows, while [wanted]; null when not. */
    suspend fun name(
        chapter: TranslatedChapter,
        from: String,
        to: String,
        mayTranslate: Boolean,
        wanted: () -> Boolean,
    ): String? {
        val global = planning.global()
        val selected = global.engine ?: return null
        val name = chapter.chapterName
        if (!global.isOn || name.isBlank() || ChapterTranslationService.sameLanguage(from, to)) return null
        if (TranslationPlanning.notReady(selected.engine, from, to) != null) return null
        val own = seriesSettings.of(chapter.series)
        val prompt = TranslationPlanning.prompt(global, own?.promptId)
        val spec = planning.spec(global, selected, chapter, listOf(name), from, to, own, prompt, false)
        val result = translator.translate(spec, TranslationCaller(mayTranslate, wanted))
        return (result as? ChapterTranslationResult.Translated)?.translations?.get(name)
            ?.takeIf { it.isNotBlank() && it != name }
    }

    private suspend fun job(
        global: TranslationPlanning.Global,
        own: EntryTranslationSettings?,
        chapter: TranslatedChapter,
        regions: List<PageRegion>,
        text: (PageRegion) -> String,
        from: String,
        to: String,
        prompt: TranslationPrompt,
        rewrite: Boolean,
        mayTranslate: Boolean,
        wanted: () -> Boolean,
    ): TranslatedPage {
        fun original(status: TranslationStatus) = TranslatedPage(regions, status)
        val selected = global.engine
            ?: return original(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        val units = regions.map(text).filter { it.isNotBlank() }.distinct()
        if (units.isEmpty()) return original(TranslationStatus.Off)
        TranslationPlanning.notReady(selected.engine, from, to)?.let { return original(it) }
        val spec = planning.spec(global, selected, chapter, units, from, to, own, prompt, rewrite)
        val result = translator.translate(spec, TranslationCaller(mayTranslate, wanted))
        val status = TranslationPlanning.statusOf(result, from, to, rewrite)
        if (!TranslationPlanning.shows(result)) return original(status)
        val lettered = regions.map { region ->
            result.translations[text(region)]?.takeIf { it.isNotBlank() }?.let { region.copy(lettering = it) }
                ?: region
        }
        return TranslatedPage(lettered, status)
    }
}
