package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.domain.translate.GlossaryTerm
import reikai.novel.local.LocalNovelSource
import reikai.translate.engine.ContextUnit
import reikai.translate.engine.LearnedName
import reikai.translate.engine.NameContract
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TagMarkup
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.answeredUnder
import reikai.translate.page.PageNames
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat
import tachiyomi.source.local.LocalSource

/** A chapter of either content type: chapter ids repeat across the two, so an id alone names no chapter. */
data class ChapterKey(val type: StoredType, val chapterId: Long)

/** The chapter a job translates, the series it belongs to, and what its storage-folder file is found by. */
data class TranslatedChapter(
    val series: EntryId,
    val chapterId: Long,
    val source: String,
    val seriesUrl: String,
    val chapterName: String,
    val chapterUrl: String,
) {
    val key: ChapterKey get() = ChapterKey(series.storedType, chapterId)

    val owner: TranslatedSeries get() = TranslatedSeries(series, source, seriesUrl)

    /**
     * The chapter's name as a unit is sent, keyed and read back, written as a line of its text is: a name with stray
     * spaces is then the heading that reads as it, not a second unit beside it.
     */
    val nameLine: String get() = TranslationSegments.lineOf(chapterName)

    /** The chapter its cache rows are stored for, so Delete translation finds a row no units file lists. */
    val cached: CachedChapter get() = CachedChapter(series.storedType, series.rawId, chapterId)
}

/**
 * A series as the storage folder finds its translations: by its source and its address there, which survive a
 * reinstall and a title the source changes.
 */
data class TranslatedSeries(val series: EntryId, val source: String, val seriesUrl: String) {
    /** It in one word, whatever row holds it. */
    val address: String get() = "$source\u0000$seriesUrl"

    fun chapter(chapterId: Long, name: String, url: String) =
        TranslatedChapter(series, chapterId, source, seriesUrl, name, url)

    /**
     * The series itself among the names its folder keeps, for its title, description and tags ([DetailsTexts]): at an
     * address no chapter has, so what deletes or moves chapters passes it over, an older build included.
     */
    val ownTexts: TranslatedChapter get() = chapter(-series.rawId, "", OWN_TEXTS)

    // The one place a source id becomes the folder's path segment and lock key, so no two sites can spell it apart
    companion object {
        private const val OWN_TEXTS = "\u0000details"

        fun manga(id: Long, source: Long, url: String) = TranslatedSeries(EntryId.Manga(id), source.toString(), url)

        fun novel(id: Long, source: String, url: String) = TranslatedSeries(EntryId.Novel(id), source, url)

        /** A local series of [type], as a local move names it: by its row and its folder's address. */
        fun local(type: StoredType, id: Long, url: String) = when (type) {
            StoredType.MANGA -> manga(id, LocalSource.ID, url)
            StoredType.NOVELS -> novel(id, LocalNovelSource.ID, url)
        }
    }
}

/** Where a chapter's translations are kept besides the cache, so a reinstall keeps what an engine was paid for. */
interface TranslationFiles {
    /** Addresses known to have no local translation in any language, before a backup redirects file lookups. */
    suspend fun untranslatedAddresses(series: TranslatedSeries, urls: Set<String>): Set<String>

    /** [chapter]'s stored units in [to], by cache key; null when the folder cannot be read, so what it holds is unknown. */
    suspend fun read(chapter: TranslatedChapter, to: String): Map<String, String>?

    /** Merges [entries] into [chapter]'s file in [to]; true once the file holds them, false when it could not take them. */
    suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>): Boolean

    /**
     * Keeps [names], what chapters of one series were answered for theirs, in a file of its own, so no write of names
     * touches another's; false when it could not be written.
     */
    suspend fun writeNames(names: Map<TranslatedChapter, Collection<NameAnswer>>, to: String): Boolean

    /**
     * The names kept in [to] for the series of [chapters], by a listing taken now where [afresh]; null when the folder
     * cannot be read, so what it holds is unknown.
     */
    suspend fun readNames(chapters: List<TranslatedChapter>, to: String, afresh: Boolean): KeptNames?

    /** A manga chapter's processed page [index] whose pixels [key] decided, in [to]. */
    suspend fun readPage(chapter: TranslatedChapter, to: String, index: Int, key: String): KeptPage

    /**
     * Keeps a processed page in place of the page's earlier files, which a change of engine, prompt or language left
     * under another key; unless [isCurrent] holds, asked under the series' lock, nothing is written or deleted and it
     * answers [PageWrite.SUPERSEDED].
     */
    suspend fun writePage(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ): PageWrite

    /** Page [index] as its first reading lettered it, kept under [key] by [writeUnfinishedPage]. */
    suspend fun readUnfinishedPage(chapter: TranslatedChapter, to: String, index: Int, key: String): KeptPage

    /**
     * Keeps page [index] lettered from a first reading whose second was cut off, by [writePage]'s rules but beside the
     * page's other files, since it is in place of none; [writePage] of the page takes it away.
     */
    suspend fun writeUnfinishedPage(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ): PageWrite

    /** A manga chapter's read record of page [index] whose read [key] decided, in [to], kept beside its pages. */
    suspend fun readRecord(chapter: TranslatedChapter, to: String, index: Int, key: String): KeptPage

    /** Keeps a page's read record in place of its earlier ones, by [writePage]'s rules. */
    suspend fun writeRecord(
        chapter: TranslatedChapter,
        to: String,
        index: Int,
        key: String,
        bytes: ByteArray,
        isCurrent: () -> Boolean,
    ): PageWrite

    /** Deletes every novel's stored translations; false when some could not be deleted. */
    suspend fun clearAll(): Boolean

    /**
     * Deletes [chapters]' stored translations in every language, units, pages and finished marks; false when some could
     * not be deleted.
     */
    suspend fun delete(chapters: List<TranslatedChapter>): Boolean

    /** The cache keys [chapters]' units files list, in every language, so a delete takes those rows too. */
    suspend fun storedKeys(chapters: List<TranslatedChapter>): Set<String>

    /**
     * Carries each chapter's stored translation from the address the first of its pair names to the second's: its files
     * in every language, its finished marks and its own old epoch. What the second already holds stays. False while a
     * folder cannot be read or made, so the carry is tried again.
     */
    suspend fun move(moves: List<Pair<TranslatedChapter, TranslatedChapter>>): Boolean

    /**
     * Records [chapter] as translated whole into [to], with its [name] translated; null keeps one recorded before. True
     * when the record changed, false when it already said so or nothing was written.
     */
    suspend fun finish(chapter: TranslatedChapter, to: String, name: String?): Boolean

    /**
     * Of [chapters], those recorded as translated whole into [to], each with its name translated, blank for none; null
     * while a record could not be read, so which are finished cannot be told.
     */
    suspend fun finished(chapters: List<TranslatedChapter>, to: String): Map<Long, String>?

    /** Fires when a record of chapters translated whole changes. */
    val finishedChanges: Flow<Unit>

    /**
     * [series]' epochs as its folder keeps them, none when it keeps none, null when they could not be read; only to
     * find answers keyed before keys were made from what is sent, so nothing writes them any more.
     */
    suspend fun readEpochs(series: TranslatedSeries): SeriesEpochs?

    /** What the folder keeps of [series], whose answers from before keys were made from what is sent use its epochs. */
    suspend fun keepsSeries(series: TranslatedSeries): KeptSeries
}

/** What became of a processed page handed to the storage folder. */
enum class PageWrite {
    KEPT,

    /** A later plan, Clear translations, Translate again or Delete translation ended the run that made it. */
    SUPERSEDED,

    /** The folder could not take it; the page is not done, or a chapter would be finished with it missing. */
    NOT_STORED,
}

/** A processed page or read record as the storage folder answers for it, read only through [fold]. */
sealed interface KeptPage {
    data object None : KeptPage

    /** The folder could not be read, so whether the page is kept cannot be told and it must not be paid for again. */
    data object Unknown : KeptPage

    companion object {
        fun of(bytes: ByteArray): KeptPage = Held(bytes)
    }
}

// Private, so no caller reads the bytes by a cast that lets Unknown pass as None and pays for the page again
private class Held(val bytes: ByteArray) : KeptPage

/** [kept] with the page's bytes, [none] when the folder keeps none, [unknown] when it could not be read. */
fun <T> KeptPage.fold(kept: (ByteArray) -> T, none: () -> T, unknown: () -> T): T = when (this) {
    is Held -> kept(bytes)
    KeptPage.None -> none()
    KeptPage.Unknown -> unknown()
}

/** What a storage folder keeps of a series. */
enum class KeptSeries {
    NOTHING,

    /** Files, but no epochs of its own: never renewed, or renewed while the folder could not take it. */
    NO_EPOCHS,
    EPOCHS,
    UNKNOWN,
}

/**
 * A series' epoch and its chapters' own by chapter url, which keyed its units before keys were what was sent, and the
 * address each chapter carried in from another series was keyed under ([ChapterJobSpec.keyedAs]).
 */
@Serializable
data class SeriesEpochs(
    val epoch: String? = null,
    val chapters: Map<String, String> = emptyMap(),
    val keyedAs: Map<String, String> = emptyMap(),
    // The composed old epoch each of those chapters was keyed under in the series it came from
    val keyedEpochs: Map<String, String> = emptyMap(),
)

/**
 * Everything that decides a chapter's answers besides its text: what a chunk sends is built from it ([outgoing]), and
 * every key is read off that request, so no key restates an input.
 */
data class ChapterJobSpec(
    val chapter: TranslatedChapter,
    /** The kernel's units, in reading order. */
    val units: List<String>,
    val engine: TranslationEngine,
    /** The engine and its model, from [TranslationEngine]'s settings; the prompt's hash is added here. */
    val engineKey: String,
    val from: String,
    val to: String,
    val terms: List<GlossaryTerm> = emptyList(),
    val prompt: String? = null,
    /** Whether the engine is asked for the names it meets, which go to [chapter]'s own series' glossary. */
    val learnNames: Boolean = false,
    val chunkSize: Int = DEFAULT_CHUNK,
    /** How many units before each chunk an AI engine reads; not in the keys, as the chunk size is not. */
    val contextUnits: Int = DEFAULT_CONTEXT,
    /** The units before [units], as context for the first chunk: a manga page's, the page before it. Not in the keys. */
    val lead: List<ContextUnit> = emptyList(),
    /** The same chapter for the backup engine, run as its own job when this one's engine fails. */
    val backup: ChapterJobSpec? = null,
    /**
     * The stamp its plan took ([TranslationStorage.planStamp]); nothing it answers is kept once Translate again or
     * Delete translation reaches the chapter after it. Unstamped, it is always kept.
     */
    val stamp: Long = Long.MAX_VALUE,
    /** The chapter's name where it is a unit of its own rather than text of the chapter; not in the keys. */
    val nameUnit: String? = null,
    /** The chapter's name is all it asks, in a request of its own; not in the keys. */
    val isName: Boolean = false,
    /** Asked alone, as a chapter's name translated apart is, so its answer is never taken for one asked with text. */
    val alone: Boolean = false,
    /**
     * The epoch its answers were keyed under before keys were made from what is sent, null where none is looked up:
     * a unit that misses its key is looked up under the old one ([ChapterTranslator.legacyKey]) and filed anew.
     */
    val legacyEpoch: String? = null,
    /**
     * The series address its answers were keyed under where a local move carried the chapter from another series
     * ([reikai.domain.translate.EntryTranslationSettings.chapterKeyedAs]), null where that is its own.
     */
    val keyedAs: String? = null,
    /** The part of the chapter [units] are, where it goes by parts; not in the keys an answer is kept under. */
    val part: String? = null,
) {
    /** The series its answers belong to, by what survives a reinstall and a local move: type, source and address. */
    val seriesKey: String
        get() = listOf(chapter.series.storedType.name, chapter.source, keyedAs ?: chapter.seriesUrl)
            .joinToString("\u0000")

    /**
     * What the names files keep the chapter's name by, null where it is none of [units], or its text is polished in its
     * own language, which translates no name.
     */
    val askedName: String? by lazy {
        chapter.nameLine.takeIf { it in units && !ChapterTranslationService.sameLanguage(from, to) }
            ?.let { ChapterNameTranslation.askedOf(it, terms) }
    }

    /** Whether [unit] is the chapter's name and no text of it, so only the names files keep its answer. */
    fun isOnlyName(unit: String) = askedName != null && unit == chapter.nameLine && (isName || unit == nameUnit)

    /** This spec and its backup's, stamped [stamp]. */
    fun stamped(stamp: Long): ChapterJobSpec = copy(stamp = stamp, backup = backup?.stamped(stamp))

    /** [unit] with the glossary's names swapped in: what its request sends, and what its key reads the terms off. */
    fun swapOf(unit: String): GlossarySwap = GlossarySwap.of(unit, terms, TranslationSegments.isSpaced(from))

    /** [unit] as it is sent. */
    fun sentAs(unit: String): String = swapOf(unit).text

    /** [texts] as they go out after [context]: the one builder both a chunk's send and every key read. */
    fun outgoing(texts: List<String>, context: List<ContextUnit> = emptyList()): Outgoing {
        val swaps = texts.map(::swapOf)
        val prompted = engine.takesPrompt
        return Outgoing(
            TranslationRequest(
                texts = swaps.map { it.text },
                from = from,
                to = to,
                context = context,
                prompt = prompt,
                terms = if (prompted) GlossarySwap.listed(texts, terms) else emptyList(),
                learnNames = prompted && learnNames,
            ),
            swaps,
        )
    }

    /** The part of every key that is the same for each text of a request: the engine and the request's own settings. */
    val sentInputs: List<String> get() = ChapterTranslator.inputsOf(engineKey, outgoing(emptyList()).request)

    // Its units' keys, so a caller joins only a job answering its own text under its own inputs: a manga page is one of
    // several per chapter; its own inputs too, as a page with no text still names the engine that answered it
    internal val jobKey: String by lazy {
        listOfNotNull(chapter.key, part, Hash.sha256(sentInputs.joinToString("\u0000"))).joinToString("|") + "|" +
            Hash.sha256(units.joinToString("\n") { ChapterTranslator.unitKey(this, it) })
    }

    /** The job answering this spec beside [other], the chapter's other engine, whose answers it reads too. */
    internal fun keyWith(other: ChapterJobSpec?) = jobKey + other?.let { "|" + it.engineKey }.orEmpty()

    companion object {
        const val DEFAULT_CHUNK = 20
        const val DEFAULT_CONTEXT = 3
    }
}

/** A request as it goes out, with the swap each of its texts went through, which its answer is restored by. */
class Outgoing(val request: TranslationRequest, val swaps: List<GlossarySwap>)

/** How many of a chapter's paragraphs are translated so far, of [total]. */
data class TranslationProgress(val done: Int, val total: Int)

/**
 * One caller of a job: what it may spend ([consent], read live at each paid request, so an engine that starts charging
 * mid-run is refused rather than paid) and whether it still wants the chapter.
 */
class TranslationCaller(
    val consent: Consent,
    private val held: suspend () -> Unit = {},
    private val wanted: () -> Boolean,
) {
    /** Waited on before each request, for a caller still finding out whether it wants one ([SpendGate.held]). */
    suspend fun held() = held.invoke()

    fun wanted() = wanted.invoke()

    /**
     * This caller spending under [consent]: the only way to build one from another, as [wanted] alone may say yes until
     * [held] has run.
     */
    fun with(consent: Consent) = TranslationCaller(consent, held, wanted)

    val canTranslate get() = consent != Consent.KeptOnly

    /** Whether [engine] may be paid for this caller now: it still wants the chapter, and the engine is free or agreed. */
    fun mayPay(engine: TranslationEngine) = wanted() && consent.mayPay(engine)
}

/** A chapter's answers by unit text (fallback pieces included), what [TranslationSegments.rebuild] reads. */
sealed interface ChapterTranslationResult {
    /** What was answered, the lines the chapter counts as translated. */
    val translations: Map<String, String>

    /** What to show: [translations], and for a chapter given Translate again what it held before for the rest. */
    val shown: Map<String, String> get() = translations

    /**
     * Who answered what is [shown], joined as an ask joins them: the engine picked, its backup, or one picked before
     * whose lines were kept. Null where none is known.
     */
    val engine: String?

    data class Translated(override val translations: Map<String, String>, override val engine: String) :
        ChapterTranslationResult

    /** Shown as its original: what was found is carried, but the chapter is not answered whole. [error] is why the
     *  engine failed, for [Reason.ENGINE_FAILED]. */
    data class Original(
        val reason: Reason,
        override val translations: Map<String, String>,
        val error: TranslationResult.ErrorCode? = null,
        /** Given Translate again, what it held before for lines not answered anew: shown, never counted. */
        val previous: Map<String, String> = emptyMap(),
        /** A fault of its other engine that [error] is named over, which it may carry on from with no tap. */
        val beside: TranslationResult.ErrorCode? = null,
        override val engine: String? = null,
        /** [PartResult.paidCutOff]. */
        val paidCutOff: Boolean = false,
    ) : ChapterTranslationResult {
        override val shown: Map<String, String> get() = previous + translations
    }

    /** [SETTINGS_CHANGED]: the engine's settings changed while a chunk was out, so the chapter is planned again. */
    // INCOMPLETE: the engine left some units unanswered; the rest are shown, and asked again only those are sent
    enum class Reason { STOPPED, ENGINE_FAILED, NOT_ASKED, SETTINGS_CHANGED, INCOMPLETE }
}

/**
 * Translates chapters, one job per chapter and settings, which the reader, a warm, read aloud, the queue and export
 * all join rather than translating beside it, so two callers never pay for one chapter. A job reads the cache, then
 * the storage folder's file, then sends the rest chunk by chunk in reading order, storing each chunk as it lands; it
 * stops at the next chunk once no caller wants it (a chunk already sent is billed, so it finishes), and writes what
 * it added to the file as it ends. A caller that may not translate joins no job: it gets what is stored.
 */
@Inject
@SingleIn(AppScope::class)
class ChapterTranslator(
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val storage: TranslationStorage,
    private val spellings: SeriesSpellings,
    private val echoes: EchoedAnswers,
    private val paid: PaidRequests,
) {
    private val jobs = mutableMapOf<String, Job>()

    /** How far each job has got, by its job key: a chapter's page jobs and its name each have their own. */
    val progress: StateFlow<Map<String, TranslationProgress>>
        field = MutableStateFlow(emptyMap())

    private class Job(
        val spec: ChapterJobSpec,
        val other: ChapterJobSpec?,
        val key: String,
        // The storage's as it began: once Clear translations ended it, a caller starts a job of its own
        val session: TranslationStorage.Session,
    ) {
        val callers = mutableSetOf<TranslationCaller>()

        // What its callers came under, kept past a caller that left while its answer was out
        val consents = mutableSetOf<Consent>()
        val result = CompletableDeferred<ChapterTranslationResult>()

        // Under [jobs]: how many callers have joined, so a verdict on its callers knows whether one came meanwhile
        var joins = 0

        // Its chapter's translation was deleted: it sends nothing more, and stores nothing it was sent
        @Volatile var stopped = false

        // Stopped as a local move carried its chapter away: an answer already on its way is still kept for its text
        @Volatile var carried = false
    }

    /**
     * Stops the jobs of each chapter [reaches] at their next chunk, storing nothing more: it was translated again or
     * deleted. Each leaves the map at once, so a caller planning after starts its own job rather than join one stopped.
     */
    fun stop(reaches: (TranslatedChapter) -> Boolean) = end(reaches, carried = false)

    /**
     * [stop] for the chapters a local move carried away, whose answers the user discarded nothing of: an answer already
     * on its way is kept for its text, where the run planned at the new address finds it free.
     */
    fun stopCarried(reaches: (TranslatedChapter) -> Boolean) = end(reaches, carried = true)

    private fun end(reaches: (TranslatedChapter) -> Boolean, carried: Boolean) = synchronized(jobs) {
        jobs.values.filter { reaches(it.spec.chapter) }.forEach {
            it.stopped = true
            it.carried = carried
            jobs -= it.key
        }
    }

    /**
     * [spec]'s chapter, through its job, and through its backup's job for the units it left unanswered, when its engine
     * fails or leaves some blank; each job reads what the other stored, so neither pays for a unit the other answered,
     * and the chapter is named for the engines that answered it. A caller that may not translate is given what either
     * stored, and one whose tap paid for what is asked before, to no use, ends as it did then ([TapRecord]).
     */
    suspend fun translate(
        spec: ChapterJobSpec,
        caller: TranslationCaller,
    ): ChapterTranslationResult {
        val result = translateOne(spec, caller, spec.backup).by(spec.engine)
        val backup = spec.backup ?: return result
        if (result !is ChapterTranslationResult.Original || result.reason !in FALLS_BACK) return result
        // Refused for want of a tap, it waits for one rather than finishing on the backup
        if (result.reason == ChapterTranslationResult.Reason.NOT_ASKED && caller.canTranslate) return result
        // The backup would meet the same unreadable folder
        if (result.error == TranslationResult.ErrorCode.STORAGE_FAILED) return result
        val filled = translateOne(backup, caller, spec.copy(backup = null)).by(backup.engine)
        // Stopped (its translation deleted or renewed) or replanned, nothing is read back, or the read would file it again
        if (filled is ChapterTranslationResult.Original && filled.reason in ENDED) {
            return filled.copy(translations = result.translations + filled.translations)
        }
        // Read again through the main job's view, which holds both engines' answers and names them
        val both = translateOne(spec, TranslationCaller(Consent.KeptOnly) { false }, backup)
        if (both is ChapterTranslationResult.Translated) return both
        val short = filled as? ChapterTranslationResult.Original ?: result
        // Retry would pay the main engine for the same runaway answer, which the backup's own fault must not hide
        val named = when {
            result.paidCutOff && short.error !in TranslationRun.FATAL -> result
            short.error != null -> short
            else -> result
        }
        return ChapterTranslationResult.Original(
            short.reason,
            both.translations,
            named.error,
            previous = (both as? ChapterTranslationResult.Original)?.previous.orEmpty(),
            beside = listOfNotNull(result.error, short.error).firstOrNull { !it.isReply },
            engine = both.engine,
            paidCutOff = named.paidCutOff,
        )
    }

    private fun ChapterTranslationResult.by(engine: TranslationEngine) =
        if (this is ChapterTranslationResult.Original && error == TranslationResult.ErrorCode.CUT_OFF) {
            copy(paidCutOff = engine.chargesPerUse)
        } else {
            this
        }

    /** What is kept of [spec]'s units, its backup's answers included, given the [names] files as read before. */
    internal suspend fun kept(spec: ChapterJobSpec, names: KeptNames): Map<String, String> =
        Stored(spec, spec.backup, names).also { it.load(mayAsk = false) }.byText()

    private suspend fun translateOne(
        spec: ChapterJobSpec,
        caller: TranslationCaller,
        other: ChapterJobSpec?,
    ): ChapterTranslationResult {
        if (!caller.canTranslate) {
            val stored = Stored(spec, other).also { it.load(mayAsk = false) }
            // Shown from what is kept alone, a chapter whose old text cannot be read fails rather than show its originals
            if (stored.previousUnreadable) {
                return stored.original(
                    ChapterTranslationResult.Reason.ENGINE_FAILED,
                    TranslationResult.ErrorCode.STORAGE_FAILED,
                )
            }
            if (stored.unfiled.isNotEmpty()) stored.session.write(spec.chapter, spec.to, stored.unfiled, spec.stamp)
            return if (stored.whole()) {
                ChapterTranslationResult.Translated(stored.byText(), stored.answeredBy())
            } else {
                stored.original(ChapterTranslationResult.Reason.NOT_ASKED)
            }
        }
        // The other engine too, so a caller whose plan has a backup never joins a job that cannot see its answers
        val key = spec.keyWith(other)
        val job = synchronized(jobs) {
            val session = storage.session()
            val joined = jobs[key]?.takeIf { it.session === session && !isOver(it) }
                ?: Job(spec, other, key, session).also {
                    jobs[key] = it
                    start(it)
                }
            joined.also {
                it.callers += caller
                it.consents += caller.consent
                it.joins++
            }
        }
        try {
            return job.result.await()
        } finally {
            synchronized(jobs) { job.callers -= caller }
        }
    }

    private fun start(job: Job) {
        appScope.launch {
            try {
                job.result.complete(run(job))
            } catch (e: Throwable) {
                // Every caller gets the failure rather than waiting on a job that is gone, an error included
                job.result.completeExceptionally(e)
                if (e !is Exception || e is CancellationException) throw e
            }
        }
    }

    // Stopped, or planned before what ended its chapter's translation though it began after, so nothing it is sent is kept
    private fun isOver(job: Job) = job.stopped || storage.isEnded(job.spec.chapter, job.spec.stamp)

    private fun leave(job: Job) = synchronized(jobs) { if (jobs[job.key] === job) jobs -= job.key }

    /**
     * Whether a caller of [job] passes [test], read outside the lock since a caller's checks may take locks of their
     * own. None passing ends the job, so it leaves the map at once, unless a caller joined while they were read: that
     * one is read too, rather than handed an end it did not cause. Every false verdict here ends the job.
     */
    private fun anyCaller(job: Job, test: (TranslationCaller) -> Boolean): Boolean {
        while (true) {
            val (callers, joins) = synchronized(jobs) { job.callers.toList() to job.joins }
            if (!isOver(job) && callers.any(test)) return true
            if (synchronized(jobs) { (job.joins == joins).also { if (it) leave(job) } }) return false
        }
    }

    private fun wanted(job: Job) = anyCaller(job) { it.wanted() }

    // A shared job pays an engine for any caller still wanting it that agreed to that engine
    private fun gateOf(job: Job) = SpendGate(
        { wanted(job) },
        held = { synchronized(jobs) { job.callers.toList() }.forEach { it.held() } },
        unstored = { synchronized(jobs) { job.consents.toList() }.forEach(Consent::unstored) },
        record = SharedRecord(
            { synchronized(jobs) { job.callers.toList() } },
            { synchronized(jobs) { job.consents.toList() } },
        ).let { if (job.spec.alone) it.ofSideRequests() else it }
            .at(listOfNotNull(storage.session().placeOf(job.spec.chapter), job.spec.part).joinToString("|")),
    ) { engine -> anyCaller(job) { it.mayPay(engine) } }

    private suspend fun run(job: Job): ChapterTranslationResult {
        val spec = job.spec
        val stored = Stored(spec, job.other)
        // By the session each chunk was sent in, so a clear drops what was answered before it and keeps what after
        val fresh = mutableMapOf<TranslationStorage.Session, MutableMap<String, String>>()
        try {
            stored.load(mayAsk = true)
            // Given Translate again, a file that cannot be read may hold old lines that would beat the paid ones once the mark
            // ended, as finishing with nothing known to be owed to it would
            if (stored.previousUnreadable) {
                return stored.original(
                    ChapterTranslationResult.Reason.ENGINE_FAILED,
                    TranslationResult.ErrorCode.STORAGE_FAILED,
                )
            }
            val missing = spec.units.filter { !stored.has(it) }
            paid.found(spec.chapter.key, spec.units.size - missing.size)
            // The folder may hold what the cache lost, so nothing is sent while it cannot be read
            if (missing.isNotEmpty() && !stored.fileRead) {
                return stored.original(
                    ChapterTranslationResult.Reason.ENGINE_FAILED,
                    TranslationResult.ErrorCode.STORAGE_FAILED,
                )
            }
            var done = spec.units.size - missing.size
            report(spec, done)
            for (chunk in missing.chunked(spec.chunkSize)) {
                if (!wanted(job)) {
                    return stored.original(ChapterTranslationResult.Reason.STOPPED)
                }
                val request = Chunk(job, chunk, stored, storage.session(), fresh)
                // Each request's answers are stored as it lands, so a failure, a stop or a cancel keeps what was paid for
                val ended = request.send()
                if (isOver(job)) {
                    return stored.original(ChapterTranslationResult.Reason.STOPPED)
                }
                done += chunk.count(stored::has)
                report(spec, done)
                ended?.let { return stored.original(it, request.error) }
            }
            // An engine that answered some paragraphs blank left them in the original: shown as it is, never taken for a
            // finished translation, and handed to the backup engine for those alone. An answer Clear translations dropped was
            // no fault of the engine's, so the chapter waits to be asked again
            if (!stored.whole()) {
                return stored.original(
                    if (job.session === storage.session()) {
                        ChapterTranslationResult.Reason.INCOMPLETE
                    } else {
                        ChapterTranslationResult.Reason.NOT_ASKED
                    },
                )
            }
            return ChapterTranslationResult.Translated(stored.byText(), stored.answeredBy())
        } finally {
            // Its end decided, it takes no caller while it files, so one coming now starts a job of its own
            leave(job)
            progress.update { it - spec.jobKey }
            withContext(NonCancellable) {
                // What the cache alone holds goes into the file too, a chapter needing no request included, and under
                // this run's answers, which are newer
                if (stored.unfiled.isNotEmpty()) {
                    fresh[stored.session] = (stored.unfiled + fresh[stored.session].orEmpty()).toMutableMap()
                }
                if (!job.stopped) {
                    fresh.forEach { (session, entries) -> session.write(spec.chapter, spec.to, entries, spec.stamp) }
                }
            }
        }
    }

    private fun report(spec: ChapterJobSpec, done: Int) =
        progress.update { it + (spec.jobKey to TranslationProgress(done, spec.units.size)) }

    /**
     * What the cache and the file hold for a chapter, keyed by the cache key of each unit and fallback piece: [spec]'s
     * own answers, and [other]'s (the chapter's other engine, main or backup) for a text [spec] has none for. What
     * an engine answered under settings since changed, found by its [KeptNote], comes before both: a text's note names the
     * answer the user asked for last.
     */
    private inner class Stored(
        private val spec: ChapterJobSpec,
        private val other: ChapterJobSpec?,
        private val names: KeptNames? = null,
    ) {
        private val texts = spec.units.flatMap { listOf(it) + TranslationSegments.fallbackTexts(it) }.distinct()
        private val keys = mutableMapOf<String, String>()
        private val found = mutableMapOf<String, String>()

        // The texts whose answer is [other]'s, for naming the engines that answered
        private val fromOther = mutableSetOf<String>()

        // The texts whose answer was asked under an engine or settings since changed, each with who gave it ([KeptNote])
        private val fromEarlier = mutableMapOf<String, String>()
        private val unders = listOfNotNull(spec, other).mapTo(HashSet()) { KeptNote.underOf(it) }

        // The chapter's name where the names files hold it, which do not say who answered it
        private var heldName: String? = null

        // When the chapter's newest entry in the names files is from, where that does not count: nothing older does either
        private var nameOver: Long? = null

        // Lines of sound marks no engine answered, each read as its punctuation: never sent and never stored
        private val marks = mutableSetOf<String>()
        val session = storage.session()

        // What the chapter held before Translate again, by text, shown where nothing answers it anew
        private var previous: Map<String, String> = emptyMap()

        // Who gave each of [previous]
        private var previousBy: Map<String, String> = emptyMap()

        /** Given Translate again, whether its file could not be read, so what it held before cannot be told. */
        var previousUnreadable = false
            private set

        /** Units the cache holds that the file did not, or that no read of the file showed. */
        var unfiled: Map<String, String> = emptyMap()
            private set

        /** Whether the file could be read, so what it lacks is known to be missing. */
        var fileRead = false
            private set

        fun keyOf(text: String) = keys.getOrPut(text) { unitKey(spec, text) }

        /** The names files are listed afresh where it [mayAsk], as another device may have bought the name since. */
        suspend fun load(mayAsk: Boolean) {
            val byKey = texts.associateBy(::keyOf)
            val byOtherKey = other?.let { spec -> texts.associateBy { unitKey(spec, it) } }.orEmpty()
            val legacyKeys = listOfNotNull(spec, other).flatMap { sent ->
                texts.mapNotNull { text -> legacyKey(sent, text)?.let { it to unitKey(sent, text) } } + rawName(sent)
            }.toMap()
            val stored = session.get(byKey.keys + byOtherKey.keys + legacyKeys.keys, spec.chapter, spec.to)
            // Read even when the cache holds everything, as only the file shows what it still lacks
            val read = session.read(spec.chapter, spec.to)
            fileRead = read != null
            val file = read.orEmpty()
            // One stored under its key from before keys were made from what is sent goes under its key now, filed as
            // one the cache alone held: it was paid for, and only its text could re-key it
            val upgraded = legacyKeys.entries.mapNotNull { (legacy, key) ->
                (stored[legacy] ?: file[legacy])?.takeIf { key !in stored && key !in file }?.let { key to it }
            }.toMap()
            val cached = stored.filterKeys { it !in legacyKeys } + upgraded
            // The chapter's own file wins over a cache row, which another chapter of the same text may have stored since
            val filed = file.filterKeys { it in byKey || it in byOtherKey }
            val fromFile = filed.filterKeys { it !in cached }
            // Unread, the file may already hold them, and filing waits for a read that can tell
            if (fromFile.isNotEmpty() ||
                upgraded.isNotEmpty()
            ) {
                session.refile(fromFile + upgraded, spec.chapter, spec.stamp)
            }
            val all = cached + filed
            val own = answers(all, byKey, spec)
            // By whether its own answer is usable, not whether one is stored: a fallback marker whose plain run was an
            // echo answers nothing, and the other engine's whole answer stands in for it
            val usable = own.filter { (text, answer) ->
                TranslationSegments.accepts(text, answer) ||
                    plainCovered(text, own)
            }
            val otherAnswers = other?.let { answers(all, byOtherKey, it) }.orEmpty()
            val others = otherAnswers.filterKeys { it !in usable }
            // Only what passed the echo check, so an echo stored before it was caught is never filed
            unfiled = if (read == null) {
                emptyMap()
            } else {
                cached.filterKeys { key ->
                    key !in file &&
                        (byKey[key]?.let(own::containsKey) ?: byOtherKey[key]?.let(otherAnswers::containsKey)) == true
                }
            }
            found += own + others
            fromOther += others.keys
            val earlier = earlier(file, texts) { session.get(it, spec.chapter, spec.to) }
            found += earlier.mapValues { it.value.first }
            fromOther -= earlier.keys
            fromEarlier += earlier.mapValues { it.value.second }
            if (read != null) {
                val notes = noted(usable.keys - earlier.keys) +
                    other?.let { noted(others.keys.filter(::has) - earlier.keys, it) }.orEmpty()
                unfiled = unfiled + notes.filter { (key, note) -> file[key] != note }
            }
            loadName(mayAsk)
            texts.filterNot(::has).forEach { text ->
                echoes.marksIn(text, spec.from, spec.to)?.let {
                    found[text] = it
                    marks += text
                }
            }
            // Given Translate again, what it held before is shown until each line is answered anew, never counted as answered
            // under the other engine's keys too, and under a key from before keys were made from what is sent
            val old = session.previous(byKey.keys + byOtherKey.keys + legacyKeys.keys, spec.chapter, spec.to)
            previousUnreadable = old == null
            if (old == null) return
            val now = old +
                legacyKeys.mapNotNull { (legacy, key) -> old[legacy]?.takeIf { key !in old }?.let { key to it } }
            val held = earlier(now, texts) { emptyMap() }
            val before =
                other?.let { answers(now, byOtherKey, it).mapValues { (_, answer) -> answer to it.engine.name } }
                    .orEmpty() + answers(now, byKey, spec).mapValues { it.value to spec.engine.name } + held
            previous = before.mapValues { it.value.first }
                .filter { (text, answer) -> TranslationSegments.accepts(text, answer) }
            previousBy = before.mapValues { it.value.second }
        }

        // From the names files, over what the chapter's own file and the cache hold of its name. One the cache alone holds
        // is filed there as from before any Translate again, but for a chapter marked by one, which reads only what came since
        private suspend fun loadName(mayAsk: Boolean) {
            val asked = spec.askedName ?: return
            val chapter = spec.chapter
            val name = chapter.nameLine
            suspend fun read(afresh: Boolean) = session.names(listOf(chapter), spec.to, afresh)
            fun KeptNames.held() = held(chapter, asked, spec.isName)
            val names = this.names ?: read(afresh = false)
                ?.let { if (mayAsk && it.held() == null) read(afresh = true) else it }
            if (names == null) fileRead = false
            val answer = names?.held()
            if (answer != null) {
                // One bought for another chapter is filed for this one too, or deleting that one would take it from here
                if (mayAsk && asked !in names.own[chapter.chapterId].orEmpty()) {
                    session.writeNames(mapOf(chapter to answer), spec.to, spec.stamp)
                }
                found[name] = answer.answer
                fromOther -= name
                fromEarlier -= name
                heldName = name
            }
            if (!spec.isOnlyName(name)) return
            val keys = listOfNotNull(spec, other).map { unitKey(it, name) }
            var late = keys.firstNotNullOfOrNull { key -> unfiled[key]?.let { key to it } }
            unfiled = unfiled - (keys + listOfNotNull(spec, other).map { KeptNote.ofText(name, it) }).toSet()
            if (answer != null || names == null) return
            // What was kept outside the names files from before the chapter's own newest entry there is over with it
            val over = names.own[chapter.chapterId]?.get(asked)
            nameOver = over
            if (over != null) {
                // Never what [load] found, which may be the chapter's own file's, from before that entry
                val since = session.paidSince(keys, chapter, spec.to, over)
                val paid = session.get(keys, chapter, spec.to).filterKeys { it in since }
                late = listOfNotNull(spec, other).firstNotNullOfOrNull { sent ->
                    val key = unitKey(sent, name)
                    answers(paid, mapOf(key to name), sent)[name]?.let { key to it }
                }
                listOf(found, fromEarlier).forEach { it -= name }
                fromOther -= name
                late?.let { (key, answer) ->
                    found[name] = answer
                    if (key != keys.first()) fromOther += name
                }
            }
            if (late == null) return
            val at = if (over != null || chapter.chapterId in names.since) session.moment() else 0
            val kept = NameAnswer(asked, late.second, late.first, at, apart = spec.isName)
            session.writeNames(mapOf(chapter to kept), spec.to, spec.stamp)
        }

        // Those of [texts] that [stored], or else [cached], answers by its note alone, each with its answer and who gave
        // it. One noted under these very settings is out of reach for a changed name, so it is asked again
        private suspend fun earlier(
            stored: Map<String, String>,
            texts: List<String>,
            cached: suspend (List<String>) -> Map<String, String>,
        ): Map<String, Pair<String, String>> {
            val notes = texts.mapNotNull { text ->
                KeptNote.of(stored[KeptNote.ofText(text, spec)])?.takeIf { it.under !in unders }?.let { text to it }
            }.toMap()
            if (notes.isEmpty()) return emptyMap()
            val byKey = notes.entries.associate { (text, note) -> note.key to text }
            val held = stored.filterKeys { it in byKey }
            val answers = answers(cached((byKey.keys - held.keys).toList()) + held, byKey, spec)
            val all = found + answers
            return answers.filter { (text, answer) ->
                TranslationSegments.accepts(text, answer) || plainCovered(text, all)
            }.mapValues { (text, answer) -> answer to notes.getValue(text).engine }
        }

        /** [texts]' notes as [by] answered them. */
        fun noted(texts: Collection<String>, by: ChapterJobSpec = spec): Map<String, String> {
            val under = KeptNote.underOf(by)
            return texts.associate {
                val key = if (by === spec) keyOf(it) else unitKey(by, it)
                KeptNote.ofText(it, by) to KeptNote(under, key, by.engine.name).encoded()
            }
        }

        // The chapter's name was sent and keyed as the source wrote it before it was sent as a line of its text, stray
        // spaces and all, so its old answer is looked up under that too
        private fun rawName(sent: ChapterJobSpec): List<Pair<String, String>> {
            val chapter = sent.chapter
            if (chapter.chapterName == chapter.nameLine || chapter.nameLine !in texts) return emptyList()
            return listOfNotNull(legacyKey(sent, chapter.chapterName)?.let { it to unitKey(sent, chapter.nameLine) })
        }

        /** What the cache now holds of [texts], taken up as this job's: another job's answers since [load]. */
        suspend fun refresh(texts: List<String>): Map<String, String> {
            // With each tagged text's plain one, or a fallback read here would stand for words this job does not hold
            val byKey = (texts + texts.map(TranslationSegments::plainOf)).associateBy(::keyOf)
            val rows = session.get(byKey.keys, spec.chapter, spec.to)
            val old = nameOver?.let { over ->
                val name = keyOf(spec.chapter.nameLine)
                setOf(name) - session.paidSince(listOf(name), spec.chapter, spec.to, over).keys
            }.orEmpty()
            val answers = answers(rows - old, byKey, spec)
            // A fallback whose words are gone, or were only the other engine's, answers nothing, so it is asked again
            val usable = answers.filter { (text, answer) ->
                TranslationSegments.accepts(text, answer) ||
                    (answer == FALLBACK && plainCovered(text, found + answers))
            }
            add(usable)
            return (found.filterKeys { it in marks } + usable).filterKeys { it in texts }
        }

        // One stored before echoes were caught reads as unanswered, so the line is asked again
        private suspend fun answers(stored: Map<String, String>, byKeyOf: Map<String, String>, sent: ChapterJobSpec) =
            echoes.usable(
                stored.filterKeys { it in byKeyOf }.mapKeys { (key, _) -> byKeyOf.getValue(key) },
                spec.from,
                spec.to,
                sent::sentAs,
            )

        /** The engines whose answers make up the chapter, its own first, joined as the ask joins them. */
        fun answeredBy(): String {
            return credit(spec.units.filter { has(it) && it !in marks && it != heldName }.map(::answerer))
                .ifEmpty { spec.engine.name }
        }

        private fun answerer(text: String) =
            fromEarlier[text] ?: other?.engine?.name?.takeIf { text in fromOther } ?: spec.engine.name

        private fun credit(names: Collection<String>) =
            (listOfNotNull(spec.engine.name, other?.engine?.name).filter { it in names } + names)
                .distinct().joinToString(TranslationPlanning.BILLED_TOGETHER)

        /** A unit answered whole, or through its fallback with every piece there. */
        fun has(unit: String): Boolean {
            val answer = found[unit] ?: return false
            return TranslationSegments.accepts(unit, answer) || plainCovered(unit, found)
        }

        /** As [has], by this job's own engine. */
        fun hasOwn(unit: String): Boolean = has(unit) && unit !in fromOther && unit !in fromEarlier

        fun add(answers: Map<String, String>) {
            found.putAll(answers)
            fromOther -= answers.keys
            fromEarlier -= answers.keys
            if (heldName in answers) heldName = null
        }

        /**
         * Every unit answered, a unit with no letters, which an engine without tags is never sent, counting as one. The
         * chapter's name sent as a unit of its own is left out, as one stored before names were translated is whole;
         * a heading of the chapter that reads as its name is not.
         */
        fun whole(): Boolean = spec.units.filter { it != spec.nameUnit }.all { has(it) || it.none(Char::isLetter) }

        /**
         * The units just before [unit] in reading order, sent or stored, each with its translation where there is a
         * whole one, so a chunk after stored units reads what precedes it too; the first reads the spec's [lead].
         */
        fun contextBefore(unit: String): List<ContextUnit> {
            val at = spec.units.indexOf(unit)
            val count = spec.contextUnits.coerceAtLeast(0)
            if (at < 0) return emptyList()
            val own = spec.units.subList(maxOf(0, at - count), at)
                .map { ContextUnit.of(it, found[it]) }
            return (spec.lead + own).takeLast(count)
        }

        fun byText(): Map<String, String> = found.toMap()

        /** The chapter short of whole, shown with what it held before Translate again where it has any ([previous]). */
        fun original(
            reason: ChapterTranslationResult.Reason,
            error: TranslationResult.ErrorCode? = null,
        ): ChapterTranslationResult.Original {
            // A line of marks answered in words before was paid for, so those stay until the chapter is whole
            val answered = found.filterKeys { it !in marks || it !in previous }
            // Marks are never an answer by themselves, so a chapter with nothing else to show has no translation
            val onlyMarks = (previous + answered).all { (text, answer) ->
                answer == echoes.marksIn(text, spec.from, spec.to)
            }
            if (onlyMarks) return ChapterTranslationResult.Original(reason, emptyMap(), error)
            val left = previous - answered.keys
            val named = answered.keys - marks - setOfNotNull(heldName)
            val by = credit(named.map(::answerer) + left.keys.map(previousBy::getValue))
            return ChapterTranslationResult.Original(reason, answered, error, left, engine = by.ifEmpty { null })
        }
    }

    private fun plainCovered(unit: String, found: Map<String, String>) =
        TranslationSegments.plainOf(unit) in found

    /**
     * One chunk, sent through [PaidRequests] with the kernel's tags kept where the engine keeps them and the fallback
     * where not. Whatever a unit failed by (left out, its tags broken, blank, an echo), it is asked again once with the
     * chunk's other failures, a unit whose tags broke as its plain text and runs; an engine that charges is asked
     * nothing again without a tap, so a unit whose tags broke keeps its words without them, and any other is left
     * unanswered and the chapter incomplete.
     */
    private inner class Chunk(
        val job: Job,
        val units: List<String>,
        val stored: Stored,
        val session: TranslationStorage.Session,
        val fresh: MutableMap<TranslationStorage.Session, MutableMap<String, String>>,
    ) {
        private val spec = job.spec
        private val context = stored.contextBefore(units.first())
        private val tagged = spec.engine.tags != TagHandling.NONE

        // The tagged units sent plain and run by run, each answered so once its plain run lands
        private val fellBack = if (tagged) mutableListOf() else units.toMutableList()

        // The words of a tagged unit whose paid answer lost its tags, to be kept as its plain text's
        private val unformatted = mutableMapOf<String, String>()

        // The names its requests listed, by their original term
        private val told = HashSet<String>()

        /** Why a request failed, which the reader names. */
        var error: TranslationResult.ErrorCode? = null
            private set

        /** How the chunk ended short, null where it was sent whole. */
        suspend fun send(): ChapterTranslationResult.Reason? {
            val asks = (if (tagged) units else pieces(units)).map(::askOf)
            val asked = withContext(gateOf(job)) {
                paid.texts(
                    spec.engine,
                    asks,
                    ::requestOf,
                    cached = { asks -> stored.refresh(asks.map { it.text }).mapKeys { (text, _) -> askOf(text) } },
                    judge = ::judged,
                    store = ::keep,
                    salvage = ::wordsOf,
                    again = { ask, answer ->
                        // Tags that broke once are not risked again: the plain text and its runs carry none to break
                        if (answer != null && tagged && ask.text in units) {
                            fellBack += ask.text
                            pieces(listOf(ask.text)).map(::askOf)
                        } else {
                            listOf(ask)
                        }
                    },
                    chapter = spec.chapter.key,
                    under = spec.engineKey,
                )
            }
            if (spec.learnNames) {
                spellings.learnFound(spec.chapter.series, spec.to, spec.terms, asked.names, asks.size, told) { name ->
                    spec.chapter.series !is EntryId.Manga || PageNames.isLearnable(name, asks.map { it.text })
                }
            }
            // A tagged unit whose plain run landed is answered so, its runs stored under keys of their own; a piece
            // answered blank is left unstored, so its words show and it is asked again in a later run
            val plainly = fellBack.filter {
                TranslationSegments.plainOf(it).let { plain ->
                    plain != it &&
                        stored.has(plain)
                }
            }
            if (plainly.isNotEmpty() && !job.stopped && asked.end != Asked.End.SettingsChanged) {
                try {
                    val _ = keep(plainly.associate { askOf(it) to FALLBACK })
                } catch (e: TranslationFailure) {
                    error = e.code
                }
            }
            return when (val end = asked.end) {
                null if error != null -> ChapterTranslationResult.Reason.ENGINE_FAILED
                null -> null
                is Asked.End.Stopped -> if (end.notAgreed) {
                    ChapterTranslationResult.Reason.NOT_ASKED
                } else {
                    ChapterTranslationResult.Reason.STOPPED
                }
                is Asked.End.Failed -> {
                    error = end.error.code
                    // The code only: a server's own text can echo what it was sent, the key included
                    logcat(LogPriority.WARN) { "${spec.engine.name} failed (${end.error.code})" }
                    ChapterTranslationResult.Reason.ENGINE_FAILED
                }
                Asked.End.SettingsChanged -> ChapterTranslationResult.Reason.SETTINGS_CHANGED
            }
        }

        private fun askOf(text: String) = Ask(text, stored.keyOf(text))

        private fun pieces(units: List<String>) = units.flatMap(TranslationSegments::fallbackTexts).distinct()

        // What an earlier request learned is told to the next. A rewrite's names are the ones it keeps, as planned
        private suspend fun requestOf(texts: List<String>): TranslationRequest {
            val request = spec.outgoing(texts, context).request
            if (!spec.engine.takesPrompt || ChapterTranslationService.sameLanguage(spec.from, spec.to)) return request
            val series = spec.chapter.series
            return request.copy(
                terms = GlossarySwap.listed(texts, spellings.namesNow(series, spec.to, spec.terms))
                    .onEach { (name) -> told += name },
                learnNames = request.learnNames && spellings.learns(series),
            )
        }

        // The glossary's names swapped back, then kept only where it answers its text: its tags whole, words where it
        // has words, and not its text handed back untranslated
        private suspend fun judged(ask: Ask, answer: String) = usable(ask, ask.text, answer)

        // A free engine is asked for the formatting; one that charges is not asked again, so the words of a unit whose own
        // tags were lost or mangled are kept as its plain text's, unless this engine has answered that itself
        private suspend fun wordsOf(ask: Ask, answer: String): String? {
            val plain = TranslationSegments.plainOf(ask.text)
            if (plain == ask.text || Spending.mayAskAgain(spec.engine)) return null
            val words = TagMarkup.cleaned(plain, answer)?.let { usable(ask, plain, it) } ?: return null
            if (!stored.hasOwn(plain)) unformatted[ask.text] = words
            return FALLBACK
        }

        private suspend fun usable(ask: Ask, text: String, answer: String): String? {
            return spec.usable(echoes, ask.text, text, answer)
        }

        // Nothing once the chapter's translation is deleted: what it was sent is not stored. Carried away, the storage keeps
        // it for its text alone ([TranslationStorage.Session.put]). Failing to store them, it still has them to file and show
        private suspend fun keep(answers: Map<Ask, String>): Boolean {
            if (job.stopped && !job.carried) return false
            // Under its plain text's own key, as a fallback's is, unless that text was answered itself
            val plain = answers.keys.mapNotNull { ask ->
                unformatted[ask.text]?.let { askOf(TranslationSegments.plainOf(ask.text)) to it }
            }
            val landed = plain.toMap() + answers
            val entries = landed.mapKeys { (ask, _) -> ask.key }
            val put = runCatchingCancellable { session.put(entries, spec.chapter, spec.stamp) }
            if (put.getOrDefault(true)) {
                keepName(landed)
                val lines = landed.keys.filterNot { spec.isOnlyName(it.text) }
                fresh.getOrPut(session, ::mutableMapOf) +=
                    lines.associate { it.key to landed.getValue(it) } + stored.noted(lines.map { it.text })
                stored.add(landed.mapKeys { (ask, _) -> ask.text })
            }
            return put.getOrThrow()
        }

        private suspend fun keepName(landed: Map<Ask, String>) {
            val asked = spec.askedName ?: return
            val (ask, answer) = landed.entries.firstOrNull { (ask, answer) ->
                ask.text == spec.chapter.nameLine && answer != FALLBACK
            } ?: return
            val at = session.moment()
            val name = NameAnswer(asked, answer, ask.key, at, apart = spec.isName, spec.engine.name)
            session.writeNames(mapOf(spec.chapter to name), spec.to, spec.stamp)
        }
    }

    companion object {
        /** Stored under a tagged unit answered through the kernel's fallback, whose pieces have keys of their own. */
        const val FALLBACK = ""

        // A job's ends that leave nothing to read back: stopped, or under settings since changed
        private val ENDED = setOf(
            ChapterTranslationResult.Reason.STOPPED,
            ChapterTranslationResult.Reason.SETTINGS_CHANGED,
        )

        // Ends whose unanswered units the backup engine fills: a failure, a caller that may not pay, a blank answer
        private val FALLS_BACK = setOf(
            ChapterTranslationResult.Reason.ENGINE_FAILED,
            ChapterTranslationResult.Reason.NOT_ASKED,
            ChapterTranslationResult.Reason.INCOMPLETE,
        )

        /**
         * A unit's cache key, read off the request it goes out in ([ChapterJobSpec.outgoing]), so it holds exactly what
         * decides the answer: the engine, the request's own settings ([inputsOf]), the text as sent, the user's terms
         * swapped into it or listed with it, whether it was asked alone, and the series where the engine reads a names list.
         * No epoch and no chapter: an answer follows its text wherever the chapter moves, and Translate again asks anew
         * under the same key, the new answer replacing the old ([TranslationStorage.renew]).
         */
        fun unitKey(spec: ChapterJobSpec, text: String): String {
            val sent = spec.outgoing(listOf(text))
            val learned = spec.terms.filterNot { it.isUsers }.mapTo(HashSet()) { it.source }
            val series = spec.seriesKey.takeIf { spec.engine.takesPrompt }
            return answerKey(spec.engineKey, sent.request, sent.swaps.single(), learned, spec.alone, series)
        }

        /**
         * The key of [request]'s one text answered by [engineKey], [swap] its swap. Its context and whether names are
         * asked for are left out, as the chunk size is, and so is a [learned] name listed with it, since the run that
         * learns one would miss its own answers on the next open. A field added to the request decides here whether it
         * keys an answer ([TranslationRequest]'s fields are pinned by ChapterTranslatorTest). [series] is the one asked
         * for, where the engine reads a names list: its learned names stay out of the key, so it keeps another series'
         * answer, spelled by that series' names, from serving this one.
         */
        internal fun answerKey(
            engineKey: String,
            request: TranslationRequest,
            swap: GlossarySwap,
            learned: Set<String>,
            alone: Boolean,
            series: String? = null,
        ): String = Hash.sha256(
            (
                inputsOf(engineKey, request) + listOfNotNull(
                    Hash.sha256(request.texts.single()),
                    swap.keyPart,
                    request.terms.filter { it.first !in learned }.sortedBy { it.first }
                        .joinToString("\u0001") { it.first + "\u0002" + it.second },
                    NAME_ALONE.takeIf { alone },
                    series,
                )
                ).joinToString("\u0000"),
        )

        /** What every key of [request] answered by [engineKey] holds, a manga page's too, whose text is not known. */
        fun inputsOf(engineKey: String, request: TranslationRequest): List<String> = listOf(
            KEY_FORM,
            engineKey,
            Hash.sha256(request.prompt.orEmpty()),
            TranslationSegments.VERSION.toString(),
            request.from,
            request.to,
        )

        /**
         * [text]'s key as answers were stored before keys were made from what is sent, by series, address and epoch;
         * null where [spec] looks none up. Read for one release so nothing paid for is asked again, then dropped.
         */
        fun legacyKey(spec: ChapterJobSpec, text: String): String? {
            val epoch = spec.legacyEpoch ?: return null
            return Hash.sha256(
                listOf(
                    spec.chapter.series.storedType.name,
                    spec.chapter.source,
                    spec.keyedAs ?: spec.chapter.seriesUrl,
                    spec.engineKey,
                    Hash.sha256(spec.prompt.orEmpty()),
                    TranslationSegments.VERSION.toString(),
                    spec.from,
                    spec.to,
                    Hash.sha256(text),
                    GlossarySwap.legacyKeyPart(text, spec.terms, TranslationSegments.isSpaced(spec.from)),
                    epoch,
                ).joinToString("\u0000"),
            )
        }

        // Leads every key made from what is sent, so none can equal one from before
        private const val KEY_FORM = "sent"
        private const val NAME_ALONE = "alone"
    }
}

/**
 * [answer] to [asked] as it is kept for [text], the glossary's names swapped back; null where it answers nothing. A name
 * still the original but for its punctuation is one left as it was, which only some names are right as.
 */
internal suspend fun ChapterJobSpec.usable(
    echoes: EchoedAnswers,
    asked: String,
    text: String,
    answer: String,
): String? {
    val given = swapOf(asked).restore(answer, TranslationSegments.isSpaced(to))
    val restored = if (isOnlyName(text) && NameContract.isSame(text, given)) text else given
    if (!TranslationSegments.accepts(text, restored)) return null
    return echoes.usable(mapOf(text to restored), from, to, ::sentAs)[text]
}

/**
 * The names an engine met in [sent] texts put into [to], learned for it into [series]' glossary, insert-if-absent so a user's own entry and
 * an earlier learned one are never changed. None that is a spelling the run [planned] to swap in, which would come back
 * as a name of its own and shadow the entry, and none the request was [told]: another member may hold it alone, and its
 * user delete it. One known but not told is learned in the spelling it is known by. None at all where more came back
 * than [sent] texts could hold, a model listing everything it saw. Of the rest, only those [holds] takes.
 */
internal suspend fun SeriesSpellings.learnFound(
    series: EntryId,
    to: String,
    planned: List<GlossaryTerm>,
    found: List<LearnedName>,
    sent: Int,
    told: Set<String>,
    holds: (LearnedName) -> Boolean = { true },
) {
    if (found.isEmpty() || found.size > maxOf(MAX_NAMES, sent)) return
    // Names are worth less than the text paid for with them, which a failure here would lose
    val _ = runCatchingCancellable {
        // As known now, another request's or member's included
        val known = namesNow(series, to, planned)
        val spelled = known.associate { it.source to it.target.trim() }
        val names = found.filter { name ->
            name.source !in told && known.none { it.target == name.source } && holds(name)
        }
        if (names.isEmpty()) return
        learn(
            series,
            names.map {
                GlossaryTerm(it.source, spelled[it.source] ?: it.target, it.kind, learned = true, language = to)
            },
        )
    }.onFailure { e -> logcat(LogPriority.WARN, e) { "Names met in a translation could not be stored" } }
}

private const val MAX_NAMES = 20
