package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.PromptStyle
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.appliesTo
import reikai.domain.translate.readInto
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.NoEngine
import reikai.translate.engine.Readiness
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult
import reikai.translate.page.RegionKind
import reikai.translate.page.free.TextDetector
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
    private val spellings: SeriesSpellings,
) {

    /**
     * Everything global a plan reads that decides answers, read once per plan, so none can be left out of the change
     * signal: any translation setting written makes a new one, and only one that differs is a change. An engine's own
     * request size and context are read in [spec] instead, as they decide no answer.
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
        /** Translate titles, for browse and details pages. */
        val translateTitles: Boolean = false,
        /** The tone, content and style choices a translate prompt carries. */
        val style: PromptStyle = PromptStyle(),
        /** [engine], else the one picked but not set up, else [NoEngine]: what a chapter's kept answers are read under. */
        val readsAs: SelectedEngine = engine ?: SelectedEngine(NoEngine, NoEngine.cacheKey),
    ) {
        /**
         * The engine titles are translated by: the picked one, with Translate titles on, while it charges nothing,
         * since browsing is never a tap asking to spend; null otherwise.
         */
        val titles: SelectedEngine? get() = engine?.takeIf { translateTitles && !it.charges }

        /**
         * Every engine of [roles] that charges, by name in role order (joined by [BILLED_TOGETHER]), null when none
         * would: what the ask names and what a tap agrees to. Every role a translation uses counts, the backup too,
         * since a failure falls through to it with no tap, so agreeing to the main engine alone is no consent for it.
         */
        fun billing(roles: Set<EngineRole>): String? = billed(roles)?.engine

        /** The engines [billing] names, each as consent is bound to it ([Spending.payee]): what a tap agrees to. */
        fun payees(roles: Set<EngineRole>): Payees? = billed(roles)?.payees

        /** What an ask over [roles] shows and what a yes to it agrees to, null when none charges. */
        fun billed(roles: Set<EngineRole>): Billing? {
            val charging = EngineRole.entries.filter { it in roles }
                .mapNotNull { role -> engineFor(role)?.takeIf { it.charges }?.engine }
                .ifEmpty { return null }
            val joined = { of: (TranslationEngine) -> String ->
                charging.map(of).distinct().joinToString(BILLED_TOGETHER)
            }
            return Billing(joined { it.name }, Payees(joined(Spending::payee)))
        }

        /**
         * A manga chapter's engines. A reader translating as it reads leaves the text engine only a cleaned page's
         * rewrite, when it [rewrites]; any other chapter's name still goes to the text engine and its backup.
         */
        fun mangaRoles(cleans: Boolean, rewrites: Boolean): Set<EngineRole> = when {
            manga.reader !is PageReaderSetup.Engine -> EngineRole.TEXT_WITH_BACKUP
            cleans && !rewrites -> setOf(EngineRole.IMAGE_READER)
            else -> EngineRole.TEXT_WITH_BACKUP + EngineRole.IMAGE_READER
        }

        /**
         * Whether a series of [type] is translated by an engine that reads its prompt and names what it meets: the text
         * engine, its backup, or for a manga a page reader that translates as it reads. One the phone's detector leads
         * only transcribes.
         */
        fun readsPrompt(type: StoredType): Boolean {
            val reader = (manga.reader as? PageReaderSetup.Engine)?.takeIf { type == StoredType.MANGA && !it.leads }
            return listOfNotNull(engine, backup, reader?.selected).any { it.engine.takesPrompt }
        }

        /** Whether a request may go to an engine off the phone, which the pacing settings then apply to. */
        val paced: Boolean get() = EngineRole.entries.any { engineFor(it)?.engine?.isOffline == false }

        private fun engineFor(role: EngineRole) = when (role) {
            EngineRole.IMAGE_READER -> (manga.reader as? PageReaderSetup.Engine)?.selected
            EngineRole.TEXT -> engine
            EngineRole.BACKUP -> backup
        }
    }

    /** What only a manga plan reads: its type's switch, and how its pages are read and lettered. */
    data class MangaGlobal(
        val translate: Boolean = false,
        val reader: PageReaderSetup = PageReaderSetup.Phone,
        val font: String = "",
        /** The font drawn lettering's English is set in; blank for the bundled one. */
        val drawnFont: String = "",
        /** The font captions are lettered in; blank for [font]. */
        val captionFont: String = "",
        /** The page detector's threshold, which decides only pages read after it changes. */
        val findText: Float = TextDetector.THRESHOLD,
        /** How far the erase grows past the text, 1 as it always has. */
        val eraseGrow: Double = 1.0,
        /** The kinds of text a raw page has lettered; one of any other is left as drawn. */
        val kinds: Set<RegionKind> = RegionKind.entries.toSet(),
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
    data class SelectedEngine(val engine: TranslationEngine, val key: String) {
        // Read with the engine too, but left out of what a change compares: charging decides no answer, so a key
        // typed restarts no chapter, and [chargeChanges] plans the chapters again instead
        val charges: Boolean = engine.chargesPerUse
    }

    /**
     * The setup now. While translation is off it names no engine and builds none, so nothing reads one: the switch
     * is read first.
     */
    fun global(): Global {
        val isOn = preferences.enabled().get()
        val engine = if (isOn) engines.selected()?.let { SelectedEngine(it, it.cacheKey) } else null
        val unset = (if (isOn && engine == null) engines.picked() else null) ?: NoEngine
        return Global(
            isOn = isOn,
            translateNovels = preferences.translateNovels().get(),
            engine = engine,
            readsAs = engine ?: SelectedEngine(unset, unset.cacheKey),
            backup = if (isOn) engines.backup()?.let { SelectedEngine(it, it.cacheKey) } else null,
            target = preferences.targetLanguage().get(),
            prompts = preferences.prompts().get(),
            promptId = preferences.promptId().get(),
            style = PromptStyle(
                preferences.promptTone().get(),
                preferences.promptContent().get(),
                preferences.promptPreserveStyle().get(),
            ),
            chunkSize = preferences.chunkSize().get().coerceAtLeast(1),
            contextUnits = preferences.contextParagraphs().get().coerceIn(0, MAX_CONTEXT),
            sourceLanguage = preferences.sourceLanguage().get(),
            improveEnglish = preferences.improveEnglish().get(),
            manga = MangaGlobal(
                translate = preferences.translateMangaPages().get(),
                reader = if (isOn) pageReader() else PageReaderSetup.Phone,
                font = preferences.letteringFont().get(),
                drawnFont = preferences.drawnFont().get(),
                captionFont = preferences.captionFont().get(),
                findText = FIND_TEXT[preferences.pageFindText().get()] ?: TextDetector.THRESHOLD,
                eraseGrow = ERASE_AROUND[preferences.pageEraseAround().get()] ?: 1.0,
                kinds = RegionKind.named(preferences.pageKinds().get()),
            ),
            translateTitles = preferences.translateTitles().get(),
        )
    }

    /**
     * The engines of [roles] that charge now, as a tap in a reader agrees to them; while translation is off
     * [PAYEES_WHILE_OFF], as nothing is asked at all then, which is no other engine.
     */
    fun readerPayees(
        roles: Set<EngineRole>,
    ): Payees? = global().let { if (it.isOn) it.payees(roles) else PAYEES_WHILE_OFF }

    /**
     * [global] as each translation setting is written, built off Main, since it may build the engines and checks
     * whether Check readings' models are here.
     */
    val setup: Flow<Global> = preferences.changes().onStart { emit(Unit) }.map { global() }.flowOn(Dispatchers.IO)

    /** Emits when an engine starts or stops charging, which a key typed into Custom HTTP or Other does. */
    val chargeChanges: Flow<Unit> = setup
        .map { setup -> EngineRole.entries.map { setup.billing(setOf(it)) != null } }
        .distinctUntilChanged()
        .drop(1)
        .map {}

    /** Emits when the page models move on, a failed download included, which no setting records. */
    val pageModelsChanges: Flow<Unit> get() = models.state.drop(1).map {}

    private fun pageReader(): PageReaderSetup {
        val choice = preferences.pageReader().get()
        if (choice == TranslationPreferences.PAGE_READER_PHONE) return PageReaderSetup.Phone
        val engine = engines.imageReader() ?: return PageReaderSetup.Unavailable(
            if (choice == TranslationPreferences.PAGE_READER_SAME && engines.selected() != null) {
                PageReaderSetup.Reason.READS_NO_IMAGES
            } else {
                PageReaderSetup.Reason.NOT_SET_UP
            },
        )
        val leads = when (preferences.pageBubbles().get()) {
            TranslationPreferences.BUBBLES_MODEL -> false
            TranslationPreferences.BUBBLES_PHONE -> true
            else -> (engine as ReadsImages).ledByDefault
        }
        val checks = when {
            !preferences.pageCheckReadings().get() -> PageReaderSetup.Checks.OFF
            models.checksReady() -> PageReaderSetup.Checks.ON
            else -> PageReaderSetup.Checks.WAITING
        }
        return PageReaderSetup.Engine(SelectedEngine(engine, engine.cacheKey), leads, checks)
    }

    /** The language texts are translated into: the setting, else the app's. */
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
        /** The series' old epochs, which keyed its answers once ([SeriesTranslationSettings.legacyEpochs]). */
        legacy: SeriesEpochs?,
        /** The chapter's name where it rides as a unit of its own ([ChapterJobSpec.nameUnit]). */
        nameUnit: String? = null,
    ): ChapterJobSpec {
        // A rewrite's text is already in the reading language, so a name it meets is no source spelling to learn
        val learnOn = own?.learnNames != false && !rewrite
        val legacyEpoch = legacy?.let { SeriesTranslationSettings.legacyEpochOf(it, chapter.chapterUrl) }
        val terms = if (rewrite) {
            glossary.terms(chapter.series.storedType, chapter.series.rawId)
                .readInto(to)
                .filter { it.appliesTo(GlossaryUses.KEEP) }
        } else {
            namesOf(chapter.series, to)
        }
        val spec = ChapterJobSpec(
            chapter = chapter,
            units = units,
            engine = selected.engine,
            engineKey = selected.key,
            from = from,
            to = to,
            // Every use of the terms in a job (the swap, the AI's list, the keys) reads only these: a rewrite keeps the
            // names set to be kept by the English fix, each also as its own spelling, since its text already holds
            // that one; a translation swaps in those set to apply before it
            terms = if (rewrite) {
                (
                    terms + terms.map {
                        it.copy(source = it.target)
                    }
                    ).distinctBy { it.source }
            } else {
                terms
            },
            nameUnit = nameUnit,
            legacyEpoch = legacyEpoch,
            keyedAs = legacy?.keyedAs?.get(chapter.chapterUrl),
        ).askedOf(selected, global, prompt, rewrite, learnOn)
        return spec.copy(backup = backupOf(spec, global, prompt, rewrite, learnOn))
    }

    /**
     * The names a translation of [series]' texts into [to] is told, those only its merged series knows included. The group changes
     * learned ones alone, which are in no key, so a merge or a new order asks nothing again.
     */
    private suspend fun namesOf(series: EntryId, to: String): List<GlossaryTerm> =
        spellings.listed(series, to).filter { it.appliesTo(GlossaryUses.SWAP) }

    /** Those of [namesOf] no user spelled, for the texts of [series] whose answers any other series shares. */
    suspend fun learnedNamesOf(series: EntryId, to: String): List<GlossaryTerm> =
        spellings.learned(series, to).filter { it.appliesTo(GlossaryUses.SWAP) }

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
        if (rewrite && !backup.engine.takesPrompt) return null
        if (backup.engine.readiness(spec.from, spec.to) != Readiness.READY) return null
        return spec.askedOf(backup, global, prompt, rewrite, learnOn)
    }

    // This job for [selected], with everything that hangs on which engine is asked
    private fun ChapterJobSpec.askedOf(
        selected: SelectedEngine,
        global: Global,
        prompt: TranslationPrompt,
        rewrite: Boolean,
        learnOn: Boolean,
    ): ChapterJobSpec {
        val takesPrompt = selected.engine.takesPrompt
        return copy(
            engine = selected.engine,
            engineKey = selected.key,
            prompt = styled(global, prompt, rewrite, chapter).takeIf { takesPrompt },
            learnNames = takesPrompt && learnOn,
            chunkSize = chunkOf(selected.engine, global),
            contextUnits = contextOf(selected.engine, global),
        )
    }

    // An engine's own counts where set, else the global ones; neither keys an answer, so a change pays for nothing again
    private fun chunkOf(engine: TranslationEngine, global: Global) =
        preferences.engineChunkSize(engine.id).get().takeIf { it > 0 } ?: global.chunkSize

    private fun contextOf(engine: TranslationEngine, global: Global) =
        preferences.engineContext(engine.id).get().takeIf { it >= 0 }?.coerceAtMost(MAX_CONTEXT) ?: global.contextUnits

    // A rewrite keeps its own wording: Improve English is no translation to set a tone for
    private fun styled(global: Global, prompt: TranslationPrompt, rewrite: Boolean, chapter: TranslatedChapter) =
        if (rewrite) {
            prompt.text
        } else {
            global.style.on(
                prompt.text,
                prose =
                chapter.series.storedType == StoredType.NOVELS,
            )
        }

    companion object {
        /** What charges while translation is off: no engine's, so no tap agrees to it. */
        val PAYEES_WHILE_OFF = Payees("")

        // The page detector's threshold for each Find text choice: lower takes fainter marks for text
        internal val FIND_TEXT = mapOf(
            TranslationPreferences.LESS to 0.4f,
            TranslationPreferences.NORMAL to TextDetector.THRESHOLD,
            TranslationPreferences.MORE to 0.2f,
        )

        // How far the erase grows past the text for each Erase around text choice, against how it always has
        internal val ERASE_AROUND = mapOf(
            TranslationPreferences.LESS to 0.75,
            TranslationPreferences.NORMAL to 1.0,
            TranslationPreferences.MORE to 1.5,
        )

        const val MAX_CONTEXT = 10

        /** Between the names of engines that charge for one translation, as the ask and a translated line show them. */
        const val BILLED_TOGETHER = " + "

        /**
         * A plan whose series' epochs from before keys were made from what is sent could not be read from its storage
         * folder, so what was paid for under them cannot be told and nothing is paid for.
         */
        val FOLDER_UNREADABLE = TranslationStatus.Original(
            TranslationStatus.Reason.ENGINE_FAILED,
            TranslationResult.ErrorCode.STORAGE_FAILED,
        )

        /** Whether [status] is [FOLDER_UNREADABLE], whatever part of the chapter it shows translated. */
        fun isFolderUnreadable(status: TranslationStatus?) = status is TranslationStatus.Original &&
            status.copy(mostlyIn = null, partly = false, barely = false) == FOLDER_UNREADABLE

        /**
         * Whether a tap that [agreed] to the engines it was asked about may pay for [billing] ([Global.billing]'s
         * names): every engine billed is one agreed to, so a tap agreeing to more covers a plan that uses fewer (a
         * manga chapter's ask names all its roles, a cleaned page's plan only its reader).
         */
        fun covers(agreed: String?, billing: String?): Boolean = billing == null ||
            (agreed != null && billing.split(BILLED_TOGETHER).all { it in agreed.split(BILLED_TOGETHER) })

        /** As [covers], over the engines a tap agreed to pay and those a plan would ([Global.payees]). */
        fun covers(agreed: Payees?, needed: Payees?): Boolean = covers(agreed?.joined, needed?.joined)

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

        /** Whether what [result] found is shown: all of it once answered, or what it has ([SHOWN_ORIGINAL]). */
        fun shows(result: ChapterTranslationResult) = result is ChapterTranslationResult.Translated ||
            (result as ChapterTranslationResult.Original).let {
                it.reason in SHOWN_ORIGINAL || it.previous.isNotEmpty()
            }
    }
}

// Shown with what it has: what may not be paid for, what the engine left partly unanswered, and what it failed part way,
// whose lines were paid for all the same
private val SHOWN_ORIGINAL = setOf(
    ChapterTranslationResult.Reason.NOT_ASKED,
    ChapterTranslationResult.Reason.INCOMPLETE,
    ChapterTranslationResult.Reason.ENGINE_FAILED,
)
