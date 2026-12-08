package reikai.novel.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import org.jsoup.Jsoup
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.library.entryLanguage
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.NovelTranslation
import reikai.domain.novel.local.LocalNovelLanguageRepository
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.ImproveEnglish
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationSwitch
import reikai.domain.translate.appliesTo
import reikai.novel.content.NovelChapterContent
import reikai.novel.content.NovelHtmlUtils
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSourceManager
import reikai.novel.source.toLangCode
import reikai.novel.translate.NovelChapterTranslation.Translation
import reikai.novel.translate.engine.EngineSelection
import tachiyomi.domain.manga.repository.MangaRepository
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
    private val mangas: MangaRepository,
    private val sources: NovelSourceManager,
    private val localLanguages: LocalNovelLanguageRepository,
    private val settings: EntryTranslationSettingsRepository,
    private val seriesSettings: SeriesTranslationSettings,
    private val glossary: GlossaryRepository,
    private val chapterLanguage: ChapterLanguage,
    private val planning: TranslationPlanning,
    private val names: ChapterNameTranslation,
    @AppCoroutineScope appScope: CoroutineScope,
) : NovelChapterTranslation {

    // A series' own translation settings changed
    private val seriesChanged = MutableSharedFlow<EntryId>(extraBufferCapacity = CHANGES_BUFFER)

    // A series' own change, of either type; null for one that reaches every series (a switch written for all novels)
    private val seriesChanges: Flow<EntryId?> = merge(
        seriesChanged,
        glossary.userTermsChanged.map { (type, id) -> EntryId.of(type, id) },
        NovelTranslation.switched.map { id -> if (id == NovelTranslation.EVERY_NOVEL) null else EntryId.Novel(id) },
    )

    // Only a snapshot that differs is a change, so every setting a plan reads is watched and nothing else is
    private val globalChanges: Flow<Unit> = merge(
        preferences.changes().onStart { emit(Unit) }.map { planning.global() }.distinctUntilChanged().drop(1).map {},
        // A model that lands translates the chapters shown as their original while it was fetched
        engines.modelsReady,
    )

    /** Every setting that decides a chapter's answers, a series' own included, which the open reader redraws for. */
    override val changes: Flow<Unit> = merge(globalChanges, seriesChanges.map {})

    private val globalVersion = AtomicLong()
    private val seriesVersions = ConcurrentHashMap<EntryId, Long>()

    init {
        appScope.launch { globalChanges.collect { globalVersion.incrementAndGet() } }
        appScope.launch {
            seriesChanges.collect { series ->
                if (series == null) globalVersion.incrementAndGet() else seriesVersions.merge(series, 1L, Long::plus)
            }
        }
    }

    /**
     * Gives [series] a new epoch, so each of its chapters (a manga's pages too, keyed by it) misses what is stored and
     * is translated again as it is opened or queued; an open novel reader redraws through [changes]. Its chapters lose
     * their finished mark until each is translated again.
     */
    suspend fun retranslate(series: EntryId) {
        settings.renewEpoch(series.storedType, series.rawId)
        seriesChanged.tryEmit(series)
        val owner = when (series) {
            is EntryId.Novel -> novels.getById(series.rawId)?.let { TranslatedSeries(series, it.source, it.title) }
            is EntryId.Manga -> mangas.getMangaByIds(listOf(series.rawId)).firstOrNull()?.let {
                TranslatedSeries(series, it.source.toString(), it.title)
            }
        }
        if (owner != null) storage.dropFinished(owner)
    }

    /**
     * Deletes [chapters]' stored translations, so each is translated again as it is opened or queued: a new epoch
     * first, so their units miss wherever they are still held, then their storage-folder files. An open reader
     * redraws through [changes]. False when a file could not be deleted.
     */
    suspend fun forget(chapters: List<NovelChapter>): Boolean {
        if (chapters.isEmpty()) return true
        val owners = novels.getByIds(chapters.map { it.novelId }.distinct()).associateBy { it.id }
        return forgetTranslated(
            chapters.mapNotNull { chapter ->
                owners[chapter.novelId]?.let { translatedChapter(it, chapter) }
            },
        )
    }

    /** [forget] for chapters of either type, by where their translations are kept. */
    suspend fun forgetTranslated(chapters: List<TranslatedChapter>): Boolean {
        if (chapters.isEmpty()) return true
        val bySeries = chapters.groupBy { it.series }
        bySeries.forEach { (series, own) ->
            settings.renewChapterEpochs(series.storedType, series.rawId, own.map { it.chapterUrl })
        }
        // Only now: a job begun before the new epoch would pay on and write the old one's answers back
        translator.stop(chapters.map { it.key })
        // Before the delete, so the reader and the queue plan again under the new epoch rather than drop the chapter
        bySeries.keys.forEach { seriesChanged.tryEmit(it) }
        return storage.delete(chapters)
    }

    /** [series]' own prompt, null for the global one. */
    suspend fun setPrompt(series: EntryId, promptId: String?) {
        settings.setPrompt(series.storedType, series.rawId, promptId)
        seriesChanged.tryEmit(series)
    }

    suspend fun setLearnNames(series: EntryId, learn: Boolean?) {
        settings.setLearnNames(series.storedType, series.rawId, learn)
        seriesChanged.tryEmit(series)
    }

    /** The language [series] is in, null to follow the global Translate from; its text is translated again. */
    suspend fun setSourceLanguage(series: EntryId, language: String?) {
        settings.setSourceLanguage(series.storedType, series.rawId, language)
        seriesChanged.tryEmit(series)
    }

    /** Whether Improve English rewrites [series]' chapters at [scope], null to follow the wider setting. */
    suspend fun setImproveEnglish(series: EntryId, scope: ImproveEnglish.Scope, on: Boolean?) {
        val (type, id) = series.storedType to series.rawId
        when (scope) {
            ImproveEnglish.Scope.Series -> settings.setFixEnglish(type, id, on)
            is ImproveEnglish.Scope.Group -> settings.setGroupFix(type, id, scope.name, on)
            is ImproveEnglish.Scope.Chapter -> settings.setChapterFix(type, id, scope.url, on)
        }
        seriesChanged.tryEmit(series)
    }

    override suspend fun improveEnglish(chapter: NovelChapter): ImproveEnglish.Menu =
        ImproveEnglish.menu(seriesSettings.of(EntryId.Novel(chapter.novelId)), chapter.url, chapter.scanlator)

    override suspend fun setImproveEnglish(chapter: NovelChapter, scope: ImproveEnglish.Scope, on: Boolean?) =
        setImproveEnglish(EntryId.Novel(chapter.novelId), scope, on)

    /** Counts [changes] that reach [series]' chapters, for the queue's chunks; another series' own change does not. */
    fun settingsVersion(series: EntryId): Long = globalVersion.get() + (seriesVersions[series] ?: 0L)

    override suspend fun translate(
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        mayTranslate: Boolean,
        wanted: () -> Boolean,
    ): Translation = translateInto(targetLanguage(), chapter, prepared, mayTranslate, wanted)

    /** As [translate], into [to] whatever the setting says now, for work that pinned its language as it began. */
    suspend fun translateInto(
        to: String,
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        mayTranslate: Boolean,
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
        val result = run(plan, TranslationCaller(mayTranslate, wanted))
        val status = TranslationPlanning.statusOf(result, plan.spec.from, plan.spec.to, plan.rewrite)
        // A stopped or failed chapter shows its original
        if (!TranslationPlanning.shows(result) || result.translations.isEmpty()) return Translation(prepared, status)
        val rebuilt = plan.segments.rebuild(result.translations, plan.spec.to)
        val title = shownName(result, chapter.name)
        // A rewrite is still text in the reading language, so the names set for such text apply to it as shown
        val html = if (plan.rewrite) {
            GlossarySwap.respellHtml(rebuilt.html, shownNames(chapter), TranslationSegments.isSpaced(to))
        } else {
            rebuilt.html
        }
        return Translation(NovelChapterContent(html, isPlainText = false), status, rebuilt.originals, title)
    }

    /**
     * [plan]'s chapter through its job, the reader's and the queue's alike, recorded as translated whole for the
     * details list once answered whole; a rewrite was already in the reading language, so it is not.
     */
    suspend fun run(plan: Planned.Job, caller: TranslationCaller): ChapterTranslationResult {
        // Taken before the work, so a Clear translations during it drops the record with the rest
        val session = storage.session()
        val result = translator.translate(plan.spec, caller).withName(plan, caller)
        if (result is ChapterTranslationResult.Translated && !plan.rewrite) {
            session.finish(plan.spec.chapter, plan.spec.to, shownName(result, plan.spec.chapter.chapterName))
        }
        return result
    }

    // With Translate chapter names on, the name of a chapter translated whole, from its own request
    private suspend fun ChapterTranslationResult.withName(plan: Planned.Job, caller: TranslationCaller) =
        if (!names.isOn || this !is ChapterTranslationResult.Translated || plan.rewrite) {
            this
        } else {
            val chapter = plan.spec.chapter
            names.translate(chapter, plan.spec.from, plan.spec.to, caller.canTranslate, caller.wanted)
                ?.let { copy(translations = translations + (chapter.chapterName to it)) } ?: this
        }

    private fun shownName(result: ChapterTranslationResult, name: String) =
        result.translations[name]?.takeIf { it.isNotBlank() && it != name }

    /** What translating [chapter] would join, or why it is not translated. */
    sealed interface Planned {
        /** [inReadingLanguage] for a chapter already in the target language, shown with the novel's names respelled. */
        data class Skip(val status: TranslationStatus, val inReadingLanguage: Boolean = false) : Planned

        class Job(val spec: ChapterJobSpec, val segments: TranslationSegments, val rewrite: Boolean = false) : Planned
    }

    suspend fun plan(chapter: NovelChapter, prepared: NovelChapterContent, to: String = targetLanguage()): Planned {
        val novel = novels.getById(chapter.novelId) ?: return Planned.Skip(TranslationStatus.Off)
        val global = planning.global()
        if (!global.isOn || !translates(novel.viewerFlags, global.translateNovels)) {
            return Planned.Skip(TranslationStatus.Off)
        }
        val selected =
            global.engine ?: return Planned.Skip(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        val engine = selected.engine
        val isLocal = LocalNovelSource.isLocal(novel.source)
        val declared = engineLanguage(
            entryLanguage(isLocal, if (isLocal) localLanguages.get(novel.url) else null, sources.langOf(novel.source)),
        )
        // A plain-text chapter is translated in its escaped HTML form, so the kernel has one path
        val html = if (prepared.isPlainText) NovelHtmlUtils.plainTextToHtml(prepared.text) else prepared.text
        val novelSettings = seriesSettings.of(EntryId.Novel(novel.id))
        // The novel's own language, else the global Translate from unless it is Detect, else what the source says,
        // else, for a source of several languages, the text read for its own where the build can, else the engine's guess
        val chosen = chosenLanguage(novelSettings?.sourceLanguage, global.sourceLanguage)
        val from = chosen?.let(::engineLanguage) ?: if (declared != AUTO) declared else identified(html) ?: AUTO
        // A chapter already in the target language is rewritten where Improve English is on and the engine reads a
        // prompt, else shown as written; the novel's prompt otherwise, whichever engine reads it
        val fix = if (sameLanguage(from, to) && engine.takesPrompt) {
            ImproveEnglish.prompt(global.prompts, global.improveEnglish, novelSettings, chapter.url, chapter.scanlator)
        } else {
            null
        }
        if (fix == null && sameLanguage(from, to)) {
            val status = if (engine.takesPrompt) TranslationStatus.AsWritten else TranslationStatus.Off
            return Planned.Skip(status, inReadingLanguage = true)
        }
        val rewrite = fix != null
        val novelPrompt = fix ?: TranslationPlanning.prompt(global, novelSettings?.promptId)
        TranslationPlanning.notReady(engine, from, to)?.let { return Planned.Skip(it) }
        val segments = TranslationSegments.ofHtml(html, Locale.forLanguageTag(from.takeIf { it != AUTO }.orEmpty()))
        if (segments.texts.isEmpty()) return Planned.Skip(TranslationStatus.Off)
        // The text's own heading goes last: a model can copy a heading sent first, then copy what follows it
        val heading = TranslationSegments.lineOf(chapter.name)
        val (headings, body) = segments.texts.partition { it == heading }
        val spec = planning.spec(
            global = global,
            selected = selected,
            chapter = translatedChapter(novel, chapter),
            // The chapter's name rides along as one more unit, so the reader can show it translated, unless it goes in a
            // request of its own; a rewrite keeps it, as only the chapter's own prompt improves it
            units = (body + headings + listOfNotNull(chapter.name.takeUnless { names.isOn && !rewrite }))
                .filter { it.isNotBlank() }.distinct(),
            from = from,
            to = to,
            own = novelSettings,
            prompt = novelPrompt,
            rewrite = rewrite,
        )
        return Planned.Job(spec, segments, rewrite)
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

    private suspend fun identified(html: String): String? =
        chapterLanguage.identify(Jsoup.parse(html).text().take(IDENTIFY_CHARS))?.let(::engineLanguage)?.takeIf {
            it !=
                AUTO
        }

    override val isOn get() = preferences.enabled().get()

    override fun translates(viewerFlags: Long): Boolean =
        isOn && translates(viewerFlags, preferences.translateNovels().get())

    private fun translates(viewerFlags: Long, globalOn: Boolean) = TranslationSwitch.translates(viewerFlags, globalOn)

    fun targetLanguage(): String = planning.target()

    override val readAheadIsFree get() = engines.selected()?.isOffline == true

    override val paid get() = engines.billingEngine() != null

    /** The engine that would charge for a chapter, null when none does. */
    val billingEngine: String? get() = engines.billingEngine()?.name

    override val bilingual get() = preferences.bilingual().get()

    override val bilingualChanges: Flow<Unit> = preferences.bilingual().changes().drop(1).map {}

    override fun progress(chapterId: Long): Flow<TranslationProgress?> =
        translator.progress.map { it[ChapterKey(StoredType.NOVELS, chapterId)] }.distinctUntilChanged()

    companion object {
        const val AUTO = "auto"

        /** The language a novel's text is in when one is set: its [own] over the [global] Translate from, Detect at
         *  either ([AUTO]) giving null, for the source and the text to say. */
        fun chosenLanguage(own: String?, global: String): String? = (own ?: global).takeIf { it != AUTO }

        // Enough text to tell a language apart; a whole chapter only costs time
        private const val IDENTIFY_CHARS = 2_000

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
    TranslatedChapter(EntryId.Novel(novel.id), chapter.id, novel.source, novel.title, chapter.name, chapter.url)
