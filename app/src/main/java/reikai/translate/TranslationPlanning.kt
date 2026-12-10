package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.entry.storedType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.appliesTo
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.Readiness
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.page.model.PageModels

/**
 * The rules every translated text of either content type is planned by, a novel chapter's or a manga page's: one
 * snapshot of the global settings, which prompt is sent, which epoch keys the answers, and the job with its backup.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationPlanning(
    private val preferences: TranslationPreferences,
    private val engines: EngineSelection,
    private val glossary: GlossaryRepository,
    private val models: PageModels,
) {

    /**
     * Everything global a plan reads, read once per plan, so a setting that decides answers cannot be left out of
     * the change signal: any translation setting written makes a new one, and only one that differs is a change.
     */
    data class Global(
        val isOn: Boolean,
        val translateNovels: Boolean,
        val engine: SelectedEngine?,
        val backup: SelectedEngine?,
        val target: String,
        val prompts: List<TranslationPrompt>,
        val promptId: String,
        val chunkSize: Int,
        val contextUnits: Int,
        val sourceLanguage: String,
        /** Improve English's rewrite prompt where a series picks none, blank for off. */
        val improveEnglish: String = "",
        val manga: MangaGlobal = MangaGlobal(),
    )

    /** What only a manga plan reads: its type's switch, and how its pages are read and lettered. */
    data class MangaGlobal(
        val translate: Boolean = false,
        val reader: PageReaderSetup = PageReaderSetup.Phone,
        val font: String = "",
    )

    /**
     * What reads manga pages, the one answer the plan, settings, the model download and the ask all read: the
     * phone's own models, an engine that reads images, or none, and why.
     */
    sealed interface PageReaderSetup {
        data object Phone : PageReaderSetup

        /** [leads]: the phone's detector finds the bubbles and the engine only transcribes them. */
        data class Engine(val selected: SelectedEngine, val leads: Boolean, val checks: Checks) : PageReaderSetup

        data class Unavailable(val reason: Reason) : PageReaderSetup

        /** Check page readings: off, on with its models here, or on and waiting for them. */
        enum class Checks { OFF, ON, WAITING }

        enum class Reason { NOT_SET_UP, READS_NO_IMAGES }
    }

    // The key is read with the engine, since its model or address may change after
    data class SelectedEngine(val engine: TranslationEngine, val key: String)

    fun global() = Global(
        isOn = preferences.enabled().get(),
        translateNovels = preferences.translateNovels().get(),
        engine = engines.selected()?.let { SelectedEngine(it, it.cacheKey) },
        backup = engines.backup()?.let { SelectedEngine(it, it.cacheKey) },
        target = preferences.targetLanguage().get(),
        prompts = preferences.prompts().get(),
        promptId = preferences.promptId().get(),
        chunkSize = preferences.chunkSize().get().coerceAtLeast(1),
        contextUnits = preferences.contextParagraphs().get().coerceIn(0, MAX_CONTEXT),
        sourceLanguage = preferences.sourceLanguage().get(),
        improveEnglish = preferences.improveEnglish().get(),
        manga = MangaGlobal(
            translate = preferences.translateMangaPages().get(),
            reader = pageReader(),
            font = preferences.letteringFont().get(),
        ),
    )

    private fun pageReader(): PageReaderSetup {
        val choice = preferences.pageReader().get()
        if (choice == TranslationPreferences.PAGE_READER_PHONE) return PageReaderSetup.Phone
        val engine = engines.engine(EngineRole.IMAGE_READER) ?: return PageReaderSetup.Unavailable(
            if (choice == TranslationPreferences.PAGE_READER_SAME && engines.selected() != null) {
                PageReaderSetup.Reason.READS_NO_IMAGES
            } else {
                PageReaderSetup.Reason.NOT_SET_UP
            },
        )
        val leads = when (preferences.pageBubbles().get()) {
            TranslationPreferences.BUBBLES_MODEL -> false
            TranslationPreferences.BUBBLES_PHONE -> true
            else -> (engine as ReadsImages).runsLocally
        }
        val checks = when {
            !preferences.pageCheckReadings().get() -> PageReaderSetup.Checks.OFF
            models.checksReady() -> PageReaderSetup.Checks.ON
            else -> PageReaderSetup.Checks.WAITING
        }
        return PageReaderSetup.Engine(SelectedEngine(engine, engine.cacheKey), leads, checks)
    }

    /** The language texts are translated into: the setting, else the device's. */
    fun target(): String = preferences.targetOrDevice()

    /**
     * The job for [units] of [chapter] under [global] and the series' [own] settings, with its backup: [prompt] goes
     * to whichever engine reads prompts, and [rewrite] keeps a backup that reads none from answering.
     */
    suspend fun spec(
        global: Global,
        selected: SelectedEngine,
        chapter: TranslatedChapter,
        units: List<String>,
        from: String,
        to: String,
        own: EntryTranslationSettings?,
        prompt: TranslationPrompt,
        rewrite: Boolean,
    ): ChapterJobSpec {
        val learnOn = own?.learnNames != false
        val takesPrompt = selected.engine.takesPrompt
        val spec = ChapterJobSpec(
            chapter = chapter,
            units = units,
            engine = selected.engine,
            engineKey = selected.key,
            from = from,
            to = to,
            epoch = epochOf(own, chapter.chapterUrl),
            // Every use of the terms in a job (the swap, the AI's list, the keys) reads only these: a rewrite keeps the
            // names set to be kept by the English fix, a translation swaps in those set to apply before it
            terms = glossary.terms(chapter.series.storedType, chapter.series.rawId)
                .filter { it.appliesTo(if (rewrite) GlossaryUses.KEEP else GlossaryUses.SWAP) },
            prompt = prompt.text.takeIf { takesPrompt },
            learnNames = takesPrompt && learnOn,
            chunkSize = global.chunkSize,
            contextUnits = global.contextUnits,
        )
        return spec.copy(backup = backupOf(spec, global, prompt, rewrite, learnOn))
    }

    /**
     * [spec] for the backup engine, or null where there is none to fall back on: none picked, it is the engine
     * itself, it cannot translate the pair now, or the text is to be polished and it reads no prompt.
     */
    private suspend fun backupOf(
        spec: ChapterJobSpec,
        global: Global,
        prompt: TranslationPrompt,
        rewrite: Boolean,
        learnOn: Boolean,
    ): ChapterJobSpec? {
        val backup = global.backup?.takeIf { it.engine !== spec.engine } ?: return null
        val takesPrompt = backup.engine.takesPrompt
        if (rewrite && !takesPrompt) return null
        if (backup.engine.readiness(spec.from, spec.to) != Readiness.READY) return null
        return spec.copy(
            engine = backup.engine,
            engineKey = backup.key,
            prompt = prompt.text.takeIf { takesPrompt },
            learnNames = takesPrompt && learnOn,
        )
    }

    companion object {
        const val MAX_CONTEXT = 10

        /**
         * The prompt an AI engine translates with: the series' own where it has one, else the global one. Never a
         * rewrite prompt, which only Improve English sends ([ImproveEnglish]).
         */
        fun prompt(global: Global, ownId: String?): TranslationPrompt {
            val prompts = global.prompts
            return prompts.firstOrNull { it.id == ownId && !it.rewrite }
                ?: prompts.firstOrNull { it.id == global.promptId && !it.rewrite }
                ?: prompts.first { it.id == TranslationPrompt.TRANSLATE }
        }

        /** Why [engine] cannot translate [from] into [to] now, or null when it can. */
        suspend fun notReady(engine: TranslationEngine, from: String, to: String): TranslationStatus? =
            when (engine.readiness(from, to)) {
                Readiness.READY -> null
                Readiness.DOWNLOADING -> TranslationStatus.Original(TranslationStatus.Reason.DOWNLOADING)
                Readiness.FAILED -> TranslationStatus.Original(TranslationStatus.Reason.LANGUAGE_MODEL_FAILED)
                Readiness.UNSUPPORTED -> TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE)
            }

        /** What [result] of a job from [from] into [to] shows as; [rewrite] for a polish. */
        fun statusOf(result: ChapterTranslationResult, from: String, to: String, rewrite: Boolean) = when (result) {
            is ChapterTranslationResult.Translated -> if (rewrite) {
                TranslationStatus.Polished(result.engine)
            } else {
                TranslationStatus.Translated(result.engine, from, to)
            }
            is ChapterTranslationResult.Original -> TranslationStatus.Original(
                when (result.reason) {
                    ChapterTranslationResult.Reason.STOPPED,
                    ChapterTranslationResult.Reason.SETTINGS_CHANGED,
                    -> TranslationStatus.Reason.STOPPED
                    ChapterTranslationResult.Reason.ENGINE_FAILED -> TranslationStatus.Reason.ENGINE_FAILED
                    ChapterTranslationResult.Reason.NOT_ASKED -> TranslationStatus.Reason.NOT_ASKED
                    ChapterTranslationResult.Reason.INCOMPLETE -> TranslationStatus.Reason.INCOMPLETE
                },
                result.error,
            )
        }

        /** Whether what [result] found is shown: all of it once answered, or what is stored where nobody may pay. */
        fun shows(result: ChapterTranslationResult) = result is ChapterTranslationResult.Translated ||
            (result as ChapterTranslationResult.Original).reason in SHOWN_ORIGINAL

        // A chapter with no epoch of its own keys its units by the series' alone, as they were written before forget
        private fun epochOf(own: EntryTranslationSettings?, chapterUrl: String): String {
            val seriesEpoch = own?.epoch ?: EntryTranslationSettingsRepository.FIRST_EPOCH
            val chapterEpoch = own?.chapterEpochs?.get(chapterUrl) ?: return seriesEpoch
            return "$seriesEpoch/$chapterEpoch"
        }
    }
}

// Shown with what is stored: what may not be paid for, and what the engine left partly unanswered
private val SHOWN_ORIGINAL =
    setOf(ChapterTranslationResult.Reason.NOT_ASKED, ChapterTranslationResult.Reason.INCOMPLETE)
