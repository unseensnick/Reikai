package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import reikai.domain.library.StoredType
import reikai.domain.library.entryLanguage
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.local.LocalNovelLanguageRepository
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.NovelTranslationSettingsRepository
import reikai.domain.translate.TranslationPreferences
import reikai.novel.content.NovelChapterContent
import reikai.novel.content.NovelHtmlUtils
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSourceManager
import reikai.novel.source.toLangCode
import reikai.novel.translate.NovelChapterTranslation.Translation
import reikai.novel.translate.engine.EngineSelection
import java.util.Locale

/**
 * Decides whether a novel chapter is translated, in which languages and by which engine, and joins its chapter's
 * job. A chapter whose source language is the target's is left alone, so a novel in your own language needs no
 * setting; one whose language is unknown is sent as `auto`, for the engine to find.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ChapterTranslationService(
    private val preferences: TranslationPreferences,
    private val engines: EngineSelection,
    private val translator: ChapterTranslator,
    private val novels: NovelRepository,
    private val sources: NovelSourceManager,
    private val localLanguages: LocalNovelLanguageRepository,
    private val settings: NovelTranslationSettingsRepository,
    private val glossary: GlossaryRepository,
) : NovelChapterTranslation {

    override val changes: Flow<Unit> = merge(
        preferences.translateNovels().changes().drop(1).map {},
        preferences.engineId().changes().drop(1).map {},
        preferences.targetLanguage().changes().drop(1).map {},
        preferences.aiModel().changes().drop(1).map {},
        preferences.aiPreset().changes().drop(1).map {},
        preferences.aiBaseUrl().changes().drop(1).map {},
    )

    /** The global settings a queued chapter compares against before each chunk. */
    fun settingsNow(): String = listOf(
        preferences.translateNovels().get(),
        engines.selected()?.cacheKey,
        targetLanguage(),
    ).joinToString("|")

    override suspend fun translate(
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        mayTranslate: Boolean,
        wanted: () -> Boolean,
    ): Translation {
        val plan = when (val planned = plan(chapter, prepared)) {
            is Planned.Skip -> return Translation(prepared, planned.status)
            is Planned.Job -> planned
        }
        val result = translator.translate(plan.spec, TranslationCaller(mayTranslate, wanted))
        val status = when (result) {
            is ChapterTranslationResult.Translated -> TranslationStatus.Translated(
                plan.spec.engine.name,
                plan.spec.from,
            )
            is ChapterTranslationResult.Original -> TranslationStatus.Original(
                when (result.reason) {
                    ChapterTranslationResult.Reason.STOPPED -> TranslationStatus.Reason.STOPPED
                    ChapterTranslationResult.Reason.ENGINE_FAILED -> TranslationStatus.Reason.ENGINE_FAILED
                    ChapterTranslationResult.Reason.NOT_ASKED -> TranslationStatus.Reason.NOT_ASKED
                },
            )
        }
        // What was found is shown only where nobody may pay for the rest; a stopped or failed chapter shows its original
        val shown = result is ChapterTranslationResult.Translated ||
            (result as ChapterTranslationResult.Original).reason == ChapterTranslationResult.Reason.NOT_ASKED
        if (!shown || result.translations.isEmpty()) return Translation(prepared, status)
        val html = plan.segments.rebuild(result.translations, plan.spec.to).html
        return Translation(NovelChapterContent(html, isPlainText = false), status)
    }

    /** What translating [chapter] would join, or why it is not translated. */
    sealed interface Planned {
        data class Skip(val status: TranslationStatus) : Planned

        class Job(val spec: ChapterJobSpec, val segments: TranslationSegments) : Planned
    }

    suspend fun plan(chapter: NovelChapter, prepared: NovelChapterContent): Planned {
        if (!preferences.translateNovels().get()) return Planned.Skip(TranslationStatus.Off)
        val engine =
            engines.selected() ?: return Planned.Skip(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        val novel = novels.getById(chapter.novelId) ?: return Planned.Skip(TranslationStatus.Off)
        val isLocal = LocalNovelSource.isLocal(novel.source)
        val from = engineLanguage(
            entryLanguage(isLocal, if (isLocal) localLanguages.get(novel.url) else null, sources.langOf(novel.source)),
        )
        val to = targetLanguage()
        if (sameLanguage(from, to)) return Planned.Skip(TranslationStatus.Off)
        // A plain-text chapter is translated in its escaped HTML form, so the kernel has one path
        val html = if (prepared.isPlainText) NovelHtmlUtils.plainTextToHtml(prepared.text) else prepared.text
        val segments = TranslationSegments.ofHtml(html, Locale.forLanguageTag(from.takeIf { it != AUTO }.orEmpty()))
        if (segments.texts.isEmpty()) return Planned.Skip(TranslationStatus.Off)
        val spec = ChapterJobSpec(
            chapter = TranslatedChapter(novel.id, chapter.id, novel.source, novel.title, chapter.name, chapter.url),
            units = segments.texts,
            engine = engine,
            engineKey = engine.cacheKey,
            from = from,
            to = to,
            epoch = settings.epoch(novel.id),
            terms = glossary.terms(StoredType.NOVELS, novel.id),
            chunkSize = preferences.chunkSize().get().coerceAtLeast(1),
        )
        return Planned.Job(spec, segments)
    }

    private fun targetLanguage() = preferences.targetLanguage().get().ifBlank { Locale.getDefault().language }

    override val readAheadIsFree get() = engines.selected()?.isOffline == true

    companion object {
        const val AUTO = "auto"

        /** A source's language as the engines take it: a declared name made a code, none or several as `auto`. */
        fun engineLanguage(language: String): String = when (val code = language.toLangCode()) {
            "", "all", "other", "multi" -> AUTO
            else -> code
        }

        /** Whether [from] needs no translation into [to]: the same language, whatever region or script. */
        fun sameLanguage(from: String, to: String): Boolean =
            from != AUTO && from.substringBefore('-').equals(to.substringBefore('-'), ignoreCase = true)
    }
}
