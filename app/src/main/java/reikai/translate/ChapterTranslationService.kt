package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.local.LocalChapterMoveRepository
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.ImproveEnglish
import reikai.domain.translate.NameSpellings
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationSwitch
import reikai.domain.translate.appliesTo
import reikai.novel.content.NovelChapterContent
import reikai.novel.content.NovelHtmlUtils
import reikai.novel.source.toLangCode
import reikai.translate.NovelChapterTranslation.Translation
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.page.MissedText
import reikai.translate.page.RegionKind
import reikai.translate.page.free.TextDetector
import tachiyomi.core.common.util.lang.withIOContext
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Decides whether a novel chapter is translated, in which languages and by which engine, and joins its chapter's
 * job. A chapter whose source language is the target's is shown as written, or rewritten where Improve English is on,
 * so a novel in your own language needs no setting; one whose language is unknown is sent as `auto`, for the engine
 * to find.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ChapterTranslationService(
    private val preferences: TranslationPreferences,
    private val engines: EngineSelection,
    private val translator: ChapterTranslator,
    private val storage: TranslationStorage,
    private val novels: NovelRepository,
    private val languages: SeriesLanguage,
    private val settings: EntryTranslationSettingsRepository,
    private val seriesSettings: SeriesTranslationSettings,
    private val glossary: GlossaryRepository,
    private val chapterLanguage: ChapterLanguage,
    private val planning: TranslationPlanning,
    private val names: ChapterNameTranslation,
    private val runs: TranslationRun,
    private val moves: LocalChapterMoveRepository,
    @AppCoroutineScope appScope: CoroutineScope,
) : NovelChapterTranslation {

    // A series' own translation settings changed
    private val seriesChanged = MutableSharedFlow<EntryId>(extraBufferCapacity = CHANGES_BUFFER)

    // Chapters whose answers Translate again or Delete translation ended
    private val ended = MutableSharedFlow<Set<ChapterKey>>(extraBufferCapacity = CHANGES_BUFFER)

    // A series' own change, of either type; null for one that reaches every series (a switch written for all novels)
    private val seriesChanges: Flow<EntryId?> = merge(
        seriesChanged,
        seriesSettings.restored,
        TranslationSwitch.switched,
    )

    private val glossaryChanges = glossary.userTermsChanged.map { (type, id) -> EntryId.of(type, id) }

    // Only a snapshot that differs is a change, so every setting a plan reads is watched and nothing else is
    private val snapshots = planning.setup

    // The manga slot apart, since a page setting decides no novel's answers
    private val globalChanges: Flow<Unit> =
        snapshots.map { it.copy(manga = TranslationPlanning.MangaGlobal(), translateTitles = false) }
            .distinctUntilChanged().drop(1).map {}
    private val mangaChanges: Flow<Unit> =
        snapshots.map { it.manga.settingsOnly() }.distinctUntilChanged().drop(1).map {}

    /**
     * Every change that may alter how a chapter is planned, with the series it reaches, which the open readers and
     * the queue's wake plan again for: a setting that decides answers, a series' own included, and three that decide
     * none (a model landing or failing, the page models moving on, an engine starting or stopping to charge). Those
     * three move no [settingsVersion], which has the queue plan every chapter it is running again. A chapter recorded
     * translated whole comes too ([Replan.Finished]), for a reader showing it short of that.
     */
    override val replans: Flow<Replan> = merge(
        globalChanges.map { Replan.All },
        mangaChanges.map { Replan.Type(StoredType.MANGA) },
        seriesChanges.map { series -> series?.let { Replan.Series(it) } ?: Replan.All },
        glossaryChanges.map { Replan.Series(it, planning.spellings.groupOf(it)) },
        engines.modelsChanged.map { Replan.Readiness },
        planning.chargeChanges.map { Replan.Readiness },
        planning.pageModelsChanges.map { Replan.Type(StoredType.MANGA) },
        runs.finished.map(Replan::Finished),
        ended.map(Replan::Ended),
    )

    /**
     * Each chapter a run ended whole in the language read now ([TranslationRun.whole]): what a failed entry of the queue
     * would be tried again into, which an export pinned to another language does not make whole.
     */
    val whole: Flow<ChapterKey> = runs.whole.filter { it.second == targetLanguage() }.map { it.first }

    /** The run that made [chapter] whole in the language read now, where that still stands ([TranslationRun.wholeRun]). */
    fun wholeRun(chapter: ChapterKey) = runs.wholeRun(chapter, targetLanguage())

    private val globalVersion = AtomicLong()
    private val mangaVersion = AtomicLong()
    private val seriesVersions = ConcurrentHashMap<EntryId, Long>()

    init {
        appScope.launch { globalChanges.collect { globalVersion.incrementAndGet() } }
        appScope.launch { mangaChanges.collect { mangaVersion.incrementAndGet() } }
        appScope.launch {
            merge(seriesChanges, glossaryChanges).collect { series ->
                if (series == null) globalVersion.incrementAndGet() else seriesVersions.merge(series, 1L, Long::plus)
            }
        }
    }

    /**
     * Translate again for [chapters] ([TranslationStorage.renew]): each is translated anew as it is opened or queued, its
     * old answers kept until new ones replace them, and an open reader redraws through [replans].
     */
    suspend fun renew(chapters: List<TranslatedChapter>) {
        if (chapters.isEmpty()) return
        val reach = Reach(chapters)
        // Of the chapters that could not be marked, only those whose run was cut short meanwhile are planned again
        var cutShort = emptySet<ChapterKey>()
        try {
            storage.renew(chapters, planning.target(), { cutShort = it }) { stop(reach) }
        } finally {
            if (cutShort.isNotEmpty()) ended.emit(cutShort)
        }
        announce(reach)
    }

    /** Deletes every stored translation; false when a file could not be deleted. */
    suspend fun clearTranslated(): Boolean = storage.clear().also { moves.replayCarries() }

    /** Deletes [chapters]' stored translations ([invalidate]); false when a file could not be deleted. */
    suspend fun forgetTranslated(chapters: List<TranslatedChapter>): Boolean {
        if (chapters.isEmpty()) return true
        return invalidate(Reach(chapters))
    }

    /** The chapters a verb reaches. */
    private class Reach(val chapters: List<TranslatedChapter>) {
        private val keys = chapters.mapTo(HashSet()) { it.key }

        fun reaches(chapter: TranslatedChapter) = chapter.key in keys
    }

    /**
     * The one way stored answers are deleted, for Delete translation: under the storage's lock, lookups under the old
     * epochs retired, then every run planned before ended (its writes refused, its jobs and page runs stopped) and the
     * answers deleted, cache rows and files; only then the change announced, so a reader planning again finds nothing
     * of the old answers and its own are never deleted. False when a file could not be deleted.
     */
    private suspend fun invalidate(reach: Reach): Boolean {
        val stop = { stop(reach) }
        return announcing(reach) {
            storage.forget(
                reach.chapters,
                { kept ->
                    kept.groupBy { it.series }.forEach { (series, own) ->
                        seriesSettings.retire(series, own.map { it.chapterUrl })
                    }
                },
                stop,
            )
        }.also {
            // What was deleted may be what kept a local move's carry from holding, and others wait for it
            moves.replayCarries()
        }
    }

    // Every run planned before of what [reach] reaches: its jobs and page runs
    private fun stop(reach: Reach) {
        translator.stop(reach::reaches)
        runs.stop(reach::reaches)
    }

    // Only once the storage is changed, so a reader planning again finds what the verb left; by name ([Replan.Ended]),
    // since no other chapter of the series plans otherwise for it. One that throws part way is announced too: its runs
    // are over by then, so a reader not told would wait on them
    private suspend fun <T> announcing(reach: Reach, change: suspend () -> T): T = try {
        change()
    } finally {
        announce(reach)
    }

    private suspend fun announce(reach: Reach) = ended.emit(reach.chapters.mapTo(HashSet()) { it.key })

    /** [series]' own prompt, null for the global one. */
    suspend fun setPrompt(series: EntryId, promptId: String?) {
        settings.setPrompt(series.storedType, series.rawId, promptId)
        seriesChanged.emit(series)
    }

    suspend fun setLearnNames(series: EntryId, learn: Boolean?) {
        settings.setLearnNames(series.storedType, series.rawId, learn)
        seriesChanged.emit(series)
    }

    /** The language [series] is in, null to follow the global Translate from; for what is translated from now on. */
    suspend fun setSourceLanguage(series: EntryId, language: String?) {
        settings.setSourceLanguage(series.storedType, series.rawId, language)
        seriesChanged.emit(series)
    }

    /**
     * [series]' own Improve English: [on] null to follow the global one, and [wording] the rewrite prompt it uses, null
     * keeping the one it has. Apart from its translating prompt ([setPrompt]); following the global Improve follows
     * its wording too.
     */
    suspend fun setImprove(series: EntryId, on: Boolean?, wording: String?) {
        val (type, id) = series.storedType to series.rawId
        settings.setFixEnglish(type, id, on)
        if (wording != null || on == null) settings.setImprovePrompt(type, id, wording)
        seriesChanged.emit(series)
    }

    /** The kinds of page text [series] letters, null to follow the global Text to translate; its pages draw again. */
    suspend fun setPageKinds(series: EntryId.Manga, kinds: Set<RegionKind>?) {
        settings.setPageKinds(series.storedType, series.rawId, kinds?.let(RegionKind::stored))
        seriesChanged.emit(series)
    }

    /** Whether Improve English rewrites [series]' chapters at [scope], null to follow the wider setting. */
    suspend fun setImproveEnglish(series: EntryId, scope: ImproveEnglish.Scope, on: Boolean?) {
        val (type, id) = series.storedType to series.rawId
        when (scope) {
            // The series' own setting has one writer, so following the global one drops its own wording too
            ImproveEnglish.Scope.Series -> return setImprove(series, on, wording = null)
            is ImproveEnglish.Scope.Group -> settings.setGroupFix(type, id, scope.name, on)
            is ImproveEnglish.Scope.Chapter -> settings.setChapterFix(type, id, scope.url, on)
        }
        seriesChanged.emit(series)
    }

    override suspend fun improveEnglish(chapter: NovelChapter): ImproveEnglish.Menu? =
        improveEnglish(EntryId.Novel(chapter.novelId), chapter.url, chapter.scanlator)

    /**
     * A chapter of [series]' Improve English settings, for either reader's menu: null while the picked engine reads
     * no prompt, since Improve English is a prompt and would do nothing there.
     */
    suspend fun improveEnglish(series: EntryId, chapterUrl: String, group: String?): ImproveEnglish.Menu? {
        // Off Main: the first read builds the engines
        if (withIOContext { planning.global() }.engine?.engine?.takesPrompt != true) return null
        return ImproveEnglish.menu(seriesSettings.of(series), chapterUrl, group)
    }

    override suspend fun setImproveEnglish(chapter: NovelChapter, scope: ImproveEnglish.Scope, on: Boolean?) =
        setImproveEnglish(EntryId.Novel(chapter.novelId), scope, on)

    /**
     * Counts [replans] that reach [series]' chapters, on which the queue checks a running one's plan; another series' own
     * change does not.
     */
    fun settingsVersion(series: EntryId): Long = globalVersion.get() + (seriesVersions[series] ?: 0L) +
        (if (series is EntryId.Manga) mangaVersion.get() else 0L)

    override suspend fun translate(
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        consent: Consent,
        wanted: () -> Boolean,
    ): Translation = translateInto(targetLanguage(), chapter, prepared, consent, wanted = wanted)

    /**
     * As [translate], into [to] whatever the setting says now, for work that pinned its language as it began. A chapter
     * no engine can translate now ([Planned.Job.unready]) is read from what is kept, sending nothing, so neither the
     * engine picked nor a backup is asked for it; short of whole it says what it waits on.
     */
    suspend fun translateInto(
        to: String,
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        consent: Consent,
        wanted: () -> Boolean,
    ): Translation {
        val plan = when (val planned = plan(chapter, prepared, to)) {
            is Planned.Skip -> return if (planned.inReadingLanguage) {
                respelled(chapter, prepared, to, planned.status)
            } else {
                Translation(prepared, planned.status)
            }
            is Planned.Job -> planned
        }
        val agreed = if (plan.unready != null) Consent.KeptOnly else consent
        val result = run(plan, TranslationCaller(agreed, wanted = wanted))
        val ended = TranslationPlanning.statusOf(result, plan.spec.from, plan.spec.to, plan.rewrite)
        // Asked nothing, a chapter short of whole says what its engine waits on, not that nobody asked
        val unasked = (ended as? TranslationStatus.Original)?.reason == TranslationStatus.Reason.NOT_ASKED
        val status = plan.unready?.takeIf { unasked } ?: ended
        val name = TranslationSegments.lineOf(chapter.name)
        // A stopped chapter, or one with nothing answered but its name, shows its original
        val isUnanswered = result.shown.isEmpty() ||
            (result !is ChapterTranslationResult.Translated && (result.shown.keys - name).isEmpty())
        if (!TranslationPlanning.shows(result) || isUnanswered) {
            return if (plan.unready == TranslationStatus.AsWritten) {
                respelled(chapter, prepared, to, status)
            } else {
                Translation(prepared, status)
            }
        }
        // By each unit's own original, which a rewrite's units, already in the reading language, are not
        val spellings = if (plan.rewrite) {
            NameSpellings()
        } else {
            planning.spellings.of(EntryId.Novel(chapter.novelId), plan.spec.to)
        }
        val shown = result.shown.mapValues { (unit, answer) -> spellings.respell(answer, unit, plan.spec.to) }
        val rebuilt = plan.segments.rebuild(shown + plan.asWritten.associateWith { it }, plan.spec.to)
        val title = ChapterNameTranslation.shown(name, result.translations[name])
            ?.let { spellings.respell(it, name, plan.spec.to) }
        // A rewrite is still text in the reading language, so the names set for such text apply to it as shown
        val html = if (plan.rewrite) {
            GlossarySwap.respellHtml(rebuilt.html, shownNames(chapter), TranslationSegments.isSpaced(to))
        } else {
            rebuilt.html
        }
        val mostlyIn = plan.spec.to.takeIf { rebuilt.isMostlyTranslated && !plan.rewrite }
        return Translation(
            NovelChapterContent(html, isPlainText = false),
            if (status is TranslationStatus.Original) {
                status.copy(
                    mostlyIn = mostlyIn,
                    partly = rebuilt.hasTranslation,
                    barely =
                    rebuilt.hasTranslation && rebuilt.isBarely,
                )
            } else {
                status
            },
            rebuilt.originals,
            title,
            answeredBy = result.engine?.ifEmpty { null },
            isRewrite = plan.rewrite,
        )
    }

    /** [plan]'s chapter through its run, the reader's and the queue's alike, its name among the answers once whole. */
    suspend fun run(plan: Planned.Job, caller: TranslationCaller): ChapterTranslationResult {
        val run = runs.run(plan.subject, caller)
        val name = run.name?.let { mapOf(plan.spec.chapter.nameLine to it) }.orEmpty()
        val result = chapterResultOf(listOf(run.parts.getValue(NovelSubject.TEXT)), expected = 1)
        return if (result is ChapterTranslationResult.Translated) {
            result.copy(translations = result.translations + name)
        } else {
            result
        }
    }

    /** Whether [chapter] waits for no translation but one the user taps it for ([TranslationStorage.isSettled]). */
    suspend fun isSettled(chapter: TranslatedChapter) = storage.isSettled(chapter, targetLanguage())

    override suspend fun isFinished(chapter: NovelChapter) =
        novels.getById(chapter.novelId)?.let { unfinished(listOf(translatedChapter(it, chapter))).isEmpty() } == true

    /** Forgets what [chapters] were paid for to no use ([TranslationStorage.forgetSpent]). */
    suspend fun forgetSpent(chapters: Collection<CachedChapter>) = storage.forgetSpent(chapters)

    /** Those of [chapters] not translated whole into the reading language ([TranslationStorage.unfinished]). */
    suspend fun unfinished(chapters: List<TranslatedChapter>) = storage.unfinished(chapters, targetLanguage())

    override suspend fun reached(asked: AskedChapters, chapter: NovelChapter, status: TranslationStatus): Boolean {
        if (!status.waitsForTranslate) return false
        val located = translatedChapter(novels.getById(chapter.novelId) ?: return false, chapter)
        return asked.reached(located) { isSettled(located) }
    }

    /** Whether [plan]'s chapter is recorded translated whole. */
    suspend fun isFinished(plan: Planned.Job) = storage.isFinished(plan.spec)

    /** What translating [chapter] would join, or why it is not translated. */
    sealed interface Planned {
        /** [inReadingLanguage] for a chapter already in the target language, shown with the novel's names respelled. */
        data class Skip(val status: TranslationStatus, val inReadingLanguage: Boolean = false) : Planned

        /**
         * [asWritten] the units already in the target language, never sent and rebuilt as themselves; [unready] is
         * why no engine can translate the chapter now, when it is read from what is kept alone.
         */
        class Job(
            val subject: NovelSubject,
            val segments: TranslationSegments,
            val asWritten: Set<String>,
            val unready: TranslationStatus? = null,
        ) : Planned {
            val spec get() = subject.plan.text

            val rewrite get() = subject.plan.inReadingLanguage
        }
    }

    /**
     * What translating [chapter] into [to] would do. A chapter no engine can translate now, for whatever reason, is read
     * from what is kept alone ([Planned.Job.unready]), so one translated before is still shown.
     */
    suspend fun plan(
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        to: String = targetLanguage(),
    ): Planned {
        val novel = novels.getById(chapter.novelId) ?: return Planned.Skip(TranslationStatus.Off)
        val global = planning.global()
        if (!global.isOn || !translates(novel.viewerFlags, global.translateNovels)) {
            return Planned.Skip(TranslationStatus.Off)
        }
        val selected = global.readsAs
        val engine = selected.engine
        // A plain-text chapter is translated in its escaped HTML form, so the kernel has one path
        val html = if (prepared.isPlainText) NovelHtmlUtils.plainTextToHtml(prepared.text) else prepared.text
        val own = seriesSettings.matched(TranslatedSeries.novel(novel.id, novel.source, novel.url), storage::planStamp)
            as? SeriesTranslationSettings.Matched.Read
            ?: return Planned.Skip(TranslationPlanning.FOLDER_UNREADABLE)
        val novelSettings = own.settings
        val from = languages.of(novel, novelSettings?.sourceLanguage, global.sourceLanguage, html)
        val legacy = own.legacy
        // A chapter already in the target language is rewritten where Improve English is on, else shown as written; the
        // novel's prompt otherwise, whichever engine reads it
        val fix = if (sameLanguage(from, to)) {
            ImproveEnglish.prompt(global.prompts, global.improveEnglish, novelSettings, chapter.url, chapter.scanlator)
        } else {
            null
        }
        if (fix == null && sameLanguage(from, to)) {
            return Planned.Skip(TranslationStatus.AsWritten, inReadingLanguage = true)
        }
        val rewrite = fix != null
        val novelPrompt = fix ?: TranslationPlanning.prompt(global, novelSettings?.promptId)
        val unready = when {
            global.engine == null -> TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
            // An engine that reads no prompt rewrites nothing, but one rewritten before stays so
            rewrite && !engine.takesPrompt -> TranslationStatus.AsWritten
            else -> TranslationPlanning.notReady(engine, from, to)
        }
        val segments = TranslationSegments.ofHtml(html, Locale.forLanguageTag(from.takeIf { it != AUTO }.orEmpty()))
        if (segments.texts.isEmpty()) return Planned.Skip(TranslationStatus.NoText)
        // A chapter that is all such paragraphs still goes, its name its one unit, so it is marked translated
        val asWritten = if (rewrite) emptySet() else asWritten(segments.texts, from, to)
        // The text's own heading goes last: a model can copy a heading sent first, then copy what follows it
        val translated = translatedChapter(novel, chapter)
        val name = translated.nameLine
        val (headings, body) = segments.texts.filterNot { it in asWritten }.partition { it == name }
        val namesApart = names.isOn && !rewrite
        val spec = planning.spec(
            global = global,
            selected = selected,
            chapter = translated,
            // The chapter's name rides along as one more unit, so the reader can show it translated, unless it goes in a
            // request of its own; a rewrite keeps it, as only the chapter's own prompt improves it
            units = (body + headings + listOfNotNull(name.takeUnless { namesApart }))
                .filter { it.isNotBlank() }.distinct(),
            // Only where it is no text of the chapter's own, so a heading reading as the name still has to be translated
            nameUnit = name.takeUnless { namesApart || it in segments.texts },
            from = from,
            to = to,
            own = novelSettings,
            prompt = novelPrompt,
            rewrite = rewrite,
            legacy = legacy,
        ).stamped(own.stamp)
        return Planned.Job(
            NovelSubject(RunPlan(spec, rewrite, namesApart, key = spec.jobKey)),
            segments,
            asWritten,
            unready = unready,
        )
    }

    /** [prepared], already in [to], with the user's names that apply to such text respelled ([Translation.names]). */
    private suspend fun respelled(
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        to: String,
        status: TranslationStatus,
    ): Translation {
        val names = shownNames(chapter)
        val spaced = TranslationSegments.isSpaced(to)
        val text = when {
            names.isEmpty() -> prepared.text
            prepared.isPlainText -> GlossarySwap.respell(prepared.text, names, spaced)
            else -> GlossarySwap.respellHtml(prepared.text, names, spaced)
        }
        return Translation(prepared.copy(text = text), status, names = names)
    }

    private suspend fun shownNames(chapter: NovelChapter) = glossary.terms(StoredType.NOVELS, chapter.novelId)
        .filter { it.isUsers && it.appliesTo(GlossaryUses.SHOWN) }

    /**
     * The [units] of a chapter in Chinese, Japanese or Korean ([from]) already in [to]: a paragraph with none of their
     * characters that the device identifies as [to] (an author's note in English). Only such paragraphs are looked at,
     * since identifying one costs about 6 ms on a low-end phone.
     */
    private suspend fun asWritten(units: List<String>, from: String, to: String): Set<String> {
        if (!MissedText.isWrittenInOriginal(from)) return emptySet()
        return units.filterTo(HashSet()) { unit ->
            val plain = TranslationSegments.plainOf(unit)
            plain.count(Char::isLetter) >= AS_WRITTEN_LETTERS && !MissedText.hasOriginal(plain) &&
                chapterLanguage.identify(plain)?.let(::engineLanguage)?.let { sameLanguage(it, to) } == true
        }
    }

    /** Whether translation is switched on at all; while off nothing offers it. */
    val isOn get() = preferences.enabled().get()

    override fun translates(viewerFlags: Long): Boolean =
        isOn && translates(viewerFlags, preferences.translateNovels().get())

    private fun translates(viewerFlags: Long, globalOn: Boolean) = TranslationSwitch.translates(viewerFlags, globalOn)

    fun targetLanguage(): String = planning.target()

    override val readAheadIsFree: Boolean get() {
        val global = planning.global()
        return global.engine?.engine?.isOffline == true && global.payees(EngineRole.TEXT_WITH_BACKUP) == null
    }

    /** Whether an engine is set up, which [plan] needs before anything else of a chapter is read. */
    val hasEngine get() = planning.global().engine != null

    // Off names no engine, so it counts as charging on one no engine is named: a reader's may-translate taken while
    // off is never permission to pay once the switch comes on
    override val payees get() = planning.readerPayees(EngineRole.TEXT_WITH_BACKUP)

    /** The engines that would charge for a chapter, null when none does. */
    val payeesNow: Payees? get() = planning.global().payees(EngineRole.TEXT_WITH_BACKUP)

    override val billing get() = planning.global().billed(EngineRole.TEXT_WITH_BACKUP)

    override val bilingual get() = preferences.bilingual().get()

    override val bilingualChanges: Flow<Unit> = preferences.bilingual().changes().drop(1).map {}

    override fun progress(chapterId: Long): Flow<TranslationProgress?> =
        runs.progress(ChapterKey(StoredType.NOVELS, chapterId))
            .map { run -> run?.takeIf { it.units > 0 }?.let { TranslationProgress(it.unitsDone, it.units) } }
            .distinctUntilChanged()

    companion object {
        const val AUTO = "auto"

        // Identification guesses on less; a shorter line with none of the chapter's characters is a name or a number
        private const val AS_WRITTEN_LETTERS = 20

        // Listeners only count changes, so a burst past the buffer loses nothing they need
        private const val CHANGES_BUFFER = 64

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

/** Where [chapter]'s translations are kept and which job is theirs. */
fun translatedChapter(novel: Novel, chapter: NovelChapter) =
    TranslatedSeries.novel(novel.id, novel.source, novel.url).chapter(chapter.id, chapter.name, chapter.url)

// Check readings' models landing writes no setting, so on and waiting for them compare alike: otherwise the next
// unrelated write would read as a page setting changing and plan every open manga chapter again. Find text decides no key,
// only pages read later, so it plans nothing again: a chapter run again would ask a reader of the phone's crops anew for
// pages answered but not yet kept, as its new crops miss the answers paid for
private fun TranslationPlanning.MangaGlobal.settingsOnly(): TranslationPlanning.MangaGlobal {
    val own = copy(findText = TextDetector.THRESHOLD)
    val engine = own.reader as? PageReaderSetup.Engine ?: return own
    if (engine.checks != PageReaderSetup.Checks.WAITING) return own
    return own.copy(reader = engine.copy(checks = PageReaderSetup.Checks.ON))
}
