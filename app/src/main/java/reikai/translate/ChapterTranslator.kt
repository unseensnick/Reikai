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
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.translate.engine.ContextUnit
import reikai.translate.engine.LearnedName
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.answeredUnder
import tachiyomi.core.common.util.system.logcat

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
}

/**
 * A series as the storage folder finds its translations: by its source and its address there, which survive a
 * reinstall and a title the source changes.
 */
data class TranslatedSeries(val series: EntryId, val source: String, val seriesUrl: String) {
    fun chapter(chapterId: Long, name: String, url: String) =
        TranslatedChapter(series, chapterId, source, seriesUrl, name, url)

    // The one place a source id becomes the folder's path segment and lock key, so no two sites can spell it apart
    companion object {
        fun manga(id: Long, source: Long, url: String) = TranslatedSeries(EntryId.Manga(id), source.toString(), url)

        fun novel(id: Long, source: String, url: String) = TranslatedSeries(EntryId.Novel(id), source, url)
    }
}

/** Where a chapter's translations are kept besides the cache, so a reinstall keeps what an engine was paid for. */
interface TranslationFiles {
    /** [chapter]'s stored units in [to], by cache key; null when the folder cannot be read, so what it holds is unknown. */
    suspend fun read(chapter: TranslatedChapter, to: String): Map<String, String>?

    /** Merges [entries] into [chapter]'s file in [to]. */
    suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>)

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

    /** Deletes [chapters]' stored translations in every language; false when some could not be deleted. */
    suspend fun delete(chapters: List<TranslatedChapter>): Boolean

    /** Deletes [chapters]' units files in every language, leaving their kept pages. */
    suspend fun deleteUnits(chapters: List<TranslatedChapter>)

    /** Deletes the units files of every chapter of [series] but those of [keeping], leaving their kept pages. */
    suspend fun deleteUnits(series: TranslatedSeries, keeping: List<TranslatedChapter>)

    /** Takes [chapters]' finished marks away in every language, leaving their files. */
    suspend fun unfinish(chapters: List<TranslatedChapter>)

    /**
     * Records [chapter] as translated whole into [to], with its [name] translated; null keeps one recorded before. True
     * when the record changed, false when it already said so or nothing was written.
     */
    suspend fun finish(chapter: TranslatedChapter, to: String, name: String?): Boolean

    /** Of [chapters], those recorded as translated whole into [to], each with its name translated, blank for none. */
    suspend fun finished(chapters: List<TranslatedChapter>, to: String): Map<Long, String>

    /** Forgets which of [series]' chapters were translated whole, in every language. */
    suspend fun dropFinished(series: TranslatedSeries)

    /** Fires when a record of chapters translated whole changes. */
    val finishedChanges: Flow<Unit>

    /**
     * Hands [change] [series]' epochs as its folder keeps them (none when it keeps none, null when they could not be
     * read) and keeps what it answers, unless that is null or the copy could not be read, then calls [written] once
     * the folder holds it; all under the folder's lock.
     */
    suspend fun updateEpochs(
        series: TranslatedSeries,
        written: suspend () -> Unit = {},
        change: suspend (SeriesEpochs?) -> SeriesEpochs?,
    )

    /** What the folder keeps of [series], whose kept translations are keyed by its own epochs. */
    suspend fun keepsSeries(series: TranslatedSeries): KeptSeries
}

/** What became of a processed page handed to the storage folder. */
enum class PageWrite {
    KEPT,

    /** A later plan or Clear translations replaced the run that made it, so it was dropped. */
    SUPERSEDED,

    /** The folder could not take it; the page is not done, or a chapter would be finished with it missing. */
    NOT_STORED,
}

/** A processed page as the storage folder answers for it. */
sealed interface KeptPage {
    class Bytes(val bytes: ByteArray) : KeptPage

    data object None : KeptPage

    /** The folder could not be read, so whether the page is kept cannot be told and it must not be paid for again. */
    data object Unknown : KeptPage
}

/** What a storage folder keeps of a series. */
enum class KeptSeries {
    NOTHING,

    /** Files, but no epochs of its own: never renewed, or renewed while the folder could not take it. */
    NO_EPOCHS,
    EPOCHS,
    UNKNOWN,
}

/** A series' epoch and its chapters' own by chapter url, which key every unit of theirs. */
@Serializable
data class SeriesEpochs(val epoch: String? = null, val chapters: Map<String, String> = emptyMap())

/** Everything that decides a chapter's answers besides its text, the job and every unit's key derived from it. */
data class ChapterJobSpec(
    val chapter: TranslatedChapter,
    /** The kernel's units, in reading order. */
    val units: List<String>,
    val engine: TranslationEngine,
    /** The engine and its model, from [TranslationEngine]'s settings; the prompt's hash is added here. */
    val engineKey: String,
    val from: String,
    val to: String,
    val epoch: String,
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
     * The stamp its plan took as it read the epochs ([SeriesTranslationSettings.matched]); its units are not filed once
     * the chapter is renewed after it. Unstamped, it is always filed.
     */
    val stamp: Long = Long.MAX_VALUE,
    /** The chapter's name where it is a unit of its own rather than text of the chapter; not in the keys. */
    val nameUnit: String? = null,
) {
    /** This spec and its backup's, stamped [stamp]. */
    fun stamped(stamp: Long): ChapterJobSpec = copy(stamp = stamp, backup = backup?.stamped(stamp))

    /** [unit] as it is sent, the glossary's names swapped in. */
    fun sentAs(unit: String): String = GlossarySwap.of(unit, terms, TranslationSegments.isSpaced(from)).text

    // The units too, so a caller joins only a job answering its own text: a manga page is one of several per chapter
    internal val jobKey = listOf(chapter.key, engineKey, Hash.sha256(prompt.orEmpty()), from, to, epoch)
        .joinToString("|") + "|" + Hash.sha256(units.joinToString("\n")) + "|" +
        GlossarySwap.keyPart(units.joinToString("\n"), terms, TranslationSegments.isSpaced(from))

    /** The job answering this spec beside [other], the chapter's other engine, whose answers it reads too. */
    internal fun keyWith(other: ChapterJobSpec?) = jobKey + other?.let { "|" + it.engineKey }.orEmpty()

    companion object {
        const val DEFAULT_CHUNK = 20
        const val DEFAULT_CONTEXT = 3
    }
}

/** How many of a chapter's paragraphs are translated so far, of [total]. */
data class TranslationProgress(val done: Int, val total: Int)

/**
 * One caller of a job: what it may spend ([consent], read live at each paid request, so an engine that starts charging
 * mid-run is refused rather than paid) and whether it still wants the chapter.
 */
class TranslationCaller(val consent: Consent, val wanted: () -> Boolean) {
    val canTranslate get() = consent != Consent.KeptOnly

    /** Whether [engine] may be paid for this caller now: it still wants the chapter, and the engine is free or agreed. */
    fun mayPay(engine: TranslationEngine) = wanted() && consent.mayPay(engine)
}

/** A chapter's answers by unit text (fallback pieces included), what [TranslationSegments.rebuild] reads. */
sealed interface ChapterTranslationResult {
    val translations: Map<String, String>

    /** [engine] is the one that answered: the spec's own, or its backup's after it failed. */
    data class Translated(override val translations: Map<String, String>, val engine: String) :
        ChapterTranslationResult

    /** Shown as its original: what was found is carried, but the chapter is not answered whole. [error] is why the
     *  engine failed, for [Reason.ENGINE_FAILED]. */
    data class Original(
        val reason: Reason,
        override val translations: Map<String, String>,
        val error: TranslationResult.ErrorCode? = null,
    ) : ChapterTranslationResult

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
    private val glossary: GlossaryRepository,
    private val echoes: EchoedAnswers,
    private val paid: PaidRequests,
) {
    private val jobs = mutableMapOf<String, Job>()

    /** How far each job has got, by its job key: a chapter's page jobs and its name each have their own. */
    val progress: StateFlow<Map<String, TranslationProgress>>
        field = MutableStateFlow(emptyMap())

    private class Job(val spec: ChapterJobSpec, val other: ChapterJobSpec?, val key: String) {
        val callers = mutableSetOf<TranslationCaller>()
        val result = CompletableDeferred<ChapterTranslationResult>()

        // Under [jobs]: how many callers have joined, so a verdict on its callers knows whether one came meanwhile
        var joins = 0

        // Its chapter's translation was deleted: it sends nothing more, and stores nothing it was sent
        @Volatile var stopped = false
    }

    /** Stops the jobs for [chapters] at their next chunk, storing nothing more, as their translation is deleted. */
    fun stop(chapters: Collection<ChapterKey>) = synchronized(jobs) {
        jobs.values.filter { it.spec.chapter.key in chapters }.forEach { it.stopped = true }
    }

    /**
     * [spec]'s chapter, through its job, and through its backup's job for the units it left unanswered, when its engine
     * fails or leaves some blank; each job reads what the other stored, so neither pays for a unit the other answered,
     * and the chapter is named for the engines that answered it. A caller that may not translate is given what either
     * stored.
     */
    suspend fun translate(spec: ChapterJobSpec, caller: TranslationCaller): ChapterTranslationResult {
        val result = translateOne(spec, caller, spec.backup)
        val backup = spec.backup ?: return result
        if (result !is ChapterTranslationResult.Original || result.reason !in FALLS_BACK) return result
        // Refused for want of a tap, it waits for one rather than finishing on the backup
        if (result.reason == ChapterTranslationResult.Reason.NOT_ASKED && caller.canTranslate) return result
        // The backup would meet the same unreadable folder
        if (result.error == TranslationResult.ErrorCode.STORAGE_FAILED) return result
        val filled = translateOne(backup, caller, spec.copy(backup = null))
        // Stopped (its translation deleted or renewed) or replanned, nothing is read back, or the read would file it again
        if (filled is ChapterTranslationResult.Original && filled.reason in ENDED) {
            return filled.copy(translations = result.translations + filled.translations)
        }
        // Read again through the main job's view, which holds both engines' answers and names them
        val both = translateOne(spec, TranslationCaller(Consent.KeptOnly) { false }, backup)
        if (both is ChapterTranslationResult.Translated) return both
        val short = filled as? ChapterTranslationResult.Original ?: result
        return ChapterTranslationResult.Original(short.reason, both.translations, short.error ?: result.error)
    }

    private suspend fun translateOne(
        spec: ChapterJobSpec,
        caller: TranslationCaller,
        other: ChapterJobSpec?,
    ): ChapterTranslationResult {
        if (!caller.canTranslate) {
            val stored = Stored(spec, other).also { it.load() }
            if (stored.unfiled.isNotEmpty()) stored.session.write(spec.chapter, spec.to, stored.unfiled, spec.stamp)
            return if (stored.whole()) {
                ChapterTranslationResult.Translated(stored.byText(), stored.answeredBy())
            } else {
                ChapterTranslationResult.Original(ChapterTranslationResult.Reason.NOT_ASKED, stored.byText())
            }
        }
        // The other engine too, so a caller whose plan has a backup never joins a job that cannot see its answers
        val key = spec.keyWith(other)
        val job = synchronized(jobs) {
            jobs.getOrPut(key) { Job(spec, other, key).also { start(it) } }.also {
                it.callers += caller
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

    private fun leave(job: Job) = synchronized(jobs) { if (jobs[job.key] === job) jobs -= job.key }

    /**
     * Whether a caller of [job] passes [test], read outside the lock since a caller's checks may take locks of their
     * own. None passing ends the job, so it leaves the map at once, unless a caller joined while they were read: that
     * one is read too, rather than handed an end it did not cause. Every false verdict here ends the job.
     */
    private fun anyCaller(job: Job, test: (TranslationCaller) -> Boolean): Boolean {
        while (true) {
            val (callers, joins) = synchronized(jobs) { job.callers.toList() to job.joins }
            if (!job.stopped && callers.any(test)) return true
            if (synchronized(jobs) { (job.joins == joins).also { if (it) leave(job) } }) return false
        }
    }

    private fun wanted(job: Job) = anyCaller(job) { it.wanted() }

    // A shared job pays an engine for any caller still wanting it that agreed to that engine
    private fun gateOf(job: Job) = SpendGate({ wanted(job) }) { engine -> anyCaller(job) { it.mayPay(engine) } }

    private suspend fun run(job: Job): ChapterTranslationResult {
        val spec = job.spec
        val stored = Stored(spec, job.other)
        // By the session each chunk was sent in, so a clear drops what was answered before it and keeps what after
        val fresh = mutableMapOf<TranslationStorage.Session, MutableMap<String, String>>()
        try {
            stored.load()
            val missing = spec.units.filter { !stored.has(it) }
            paid.found(spec.chapter.key, spec.units.size - missing.size)
            // The folder may hold what the cache lost, so nothing is sent while it cannot be read
            if (missing.isNotEmpty() && !stored.fileRead) {
                return ChapterTranslationResult.Original(
                    ChapterTranslationResult.Reason.ENGINE_FAILED,
                    stored.byText(),
                    TranslationResult.ErrorCode.STORAGE_FAILED,
                )
            }
            var done = spec.units.size - missing.size
            report(spec, done)
            for (chunk in missing.chunked(spec.chunkSize)) {
                if (!wanted(job)) {
                    return ChapterTranslationResult.Original(ChapterTranslationResult.Reason.STOPPED, stored.byText())
                }
                val request = Chunk(job, chunk, stored, storage.session(), fresh)
                // Each request's answers are stored as it lands, so a failure, a stop or a cancel keeps what was paid for
                val ended = request.send()
                if (job.stopped) {
                    return ChapterTranslationResult.Original(ChapterTranslationResult.Reason.STOPPED, stored.byText())
                }
                done += chunk.count(stored::has)
                report(spec, done)
                ended?.let { return ChapterTranslationResult.Original(it, stored.byText(), request.error) }
            }
            // An engine that answered some paragraphs blank left them in the original: shown as it is, never taken for a
            // finished translation, and handed to the backup engine for those alone
            if (!stored.whole()) {
                return ChapterTranslationResult.Original(ChapterTranslationResult.Reason.INCOMPLETE, stored.byText())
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
     * own answers, and [other]'s (the chapter's other engine, main or backup) for a text [spec] has none for.
     */
    private inner class Stored(private val spec: ChapterJobSpec, private val other: ChapterJobSpec?) {
        private val texts = spec.units.flatMap { listOf(it) + TranslationSegments.fallbackTexts(it) }.distinct()
        private val keys = mutableMapOf<String, String>()
        private val found = mutableMapOf<String, String>()

        // The texts whose answer is [other]'s, for naming the engines that answered
        private val fromOther = mutableSetOf<String>()
        val session = storage.session()

        /** Units the cache holds that the file did not, or that no read of the file showed. */
        var unfiled: Map<String, String> = emptyMap()
            private set

        /** Whether the file could be read, so what it lacks is known to be missing. */
        var fileRead = false
            private set

        fun keyOf(text: String) = keys.getOrPut(text) { unitKey(spec, text) }

        suspend fun load() {
            val byKey = texts.associateBy(::keyOf)
            val byOtherKey = other?.let { spec -> texts.associateBy { unitKey(spec, it) } }.orEmpty()
            val cached = session.get(byKey.keys + byOtherKey.keys)
            // Read even when the cache holds everything, as only the file shows what it still lacks
            val read = session.read(spec.chapter, spec.to)
            fileRead = read != null
            val file = read.orEmpty()
            val fromFile = file.filterKeys { (it in byKey || it in byOtherKey) && it !in cached }
            // Unread, the file may already hold them, and filing waits for a read that can tell
            if (fromFile.isNotEmpty()) session.put(fromFile)
            val all = cached + fromFile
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
        }

        /** What the cache now holds of [texts], taken up as this job's: another job's answers since [load]. */
        suspend fun refresh(texts: List<String>): Map<String, String> {
            val byKey = texts.associateBy(::keyOf)
            val answers = answers(session.get(byKey.keys), byKey, spec).filter { (text, answer) ->
                TranslationSegments.accepts(text, answer) || answer == FALLBACK
            }
            add(answers)
            return answers
        }

        // One stored before echoes were caught reads as unanswered, so the line is asked again
        private suspend fun answers(stored: Map<String, String>, byKeyOf: Map<String, String>, sent: ChapterJobSpec) =
            echoes.dropFrom(
                stored.filterKeys { it in byKeyOf }.mapKeys { (key, _) -> byKeyOf.getValue(key) },
                spec.from,
                spec.to,
                sent::sentAs,
            )

        /** The engines whose answers make up the chapter, its own first, joined as the ask joins them. */
        fun answeredBy(): String {
            val answered = spec.units.filter(::has)
            return listOfNotNull(
                spec.engine.name.takeIf { answered.any { it !in fromOther } || answered.isEmpty() },
                other?.engine?.name?.takeIf { answered.any { it in fromOther } },
            ).distinct().joinToString(TranslationPlanning.BILLED_TOGETHER)
        }

        /** A unit answered whole, or through its fallback with every piece there. */
        fun has(unit: String): Boolean {
            val answer = found[unit] ?: return false
            return TranslationSegments.accepts(unit, answer) || plainCovered(unit, found)
        }

        fun add(answers: Map<String, String>) {
            found.putAll(answers)
            fromOther -= answers.keys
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
                .map { ContextUnit(it, found[it]?.takeIf { answer -> TranslationSegments.accepts(it, answer) }) }
            return (spec.lead + own).takeLast(count)
        }

        fun byText(): Map<String, String> = found.toMap()
    }

    private fun plainCovered(unit: String, found: Map<String, String>) =
        TranslationSegments.plainOf(unit) in found

    /**
     * One chunk, sent through [PaidRequests] with the kernel's tags kept where the engine keeps them and the fallback
     * where not. Whatever a unit failed by (left out, its tags broken, blank, an echo), it is asked again once with the
     * chunk's other failures, a unit whose tags broke as its plain text and runs; an engine that charges is asked
     * nothing again without a tap, so the unit is left unanswered and the chapter incomplete.
     */
    private inner class Chunk(
        val job: Job,
        val units: List<String>,
        val stored: Stored,
        val session: TranslationStorage.Session,
        val fresh: MutableMap<TranslationStorage.Session, MutableMap<String, String>>,
    ) {
        private val spec = job.spec
        private val spaced = TranslationSegments.isSpaced(spec.from)
        private val spacedTarget = TranslationSegments.isSpaced(spec.to)
        private val context = stored.contextBefore(units.first())
        private val tagged = spec.engine.tags != TagHandling.NONE

        // The tagged units sent plain and run by run, each answered so once its plain run lands
        private val fellBack = if (tagged) mutableListOf() else units.toMutableList()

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
            if (spec.learnNames) glossary.learnFound(spec.chapter.series, spec.terms, asked.names, asks.size)
            // A tagged unit whose plain run landed is answered so, its runs stored under keys of their own; a piece
            // answered blank is left unstored, so its words show and it is asked again in a later run
            val plainly = fellBack.filter {
                TranslationSegments.plainOf(it).let { plain ->
                    plain != it &&
                        stored.has(plain)
                }
            }
            if (plainly.isNotEmpty() && !job.stopped && asked.end != Asked.End.SettingsChanged) {
                keep(plainly.associate { askOf(it) to FALLBACK })
            }
            return when (val end = asked.end) {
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

        private fun requestOf(texts: List<String>) = TranslationRequest(
            texts = texts.map { GlossarySwap.of(it, spec.terms, spaced).text },
            from = spec.from,
            to = spec.to,
            context = context,
            prompt = spec.prompt,
            terms = if (spec.engine.takesPrompt) GlossarySwap.listed(texts, spec.terms) else emptyList(),
            learnNames = spec.engine.takesPrompt && spec.learnNames,
        )

        // The glossary's names swapped back, then kept only where it answers its text: its tags whole, words where it
        // has words, and not its text handed back untranslated
        private suspend fun judged(ask: Ask, answer: String): String? {
            val restored = GlossarySwap.of(ask.text, spec.terms, spaced).restore(answer, spacedTarget)
            if (!TranslationSegments.accepts(ask.text, restored)) return null
            return echoes.dropFrom(mapOf(ask.text to restored), spec.from, spec.to, spec::sentAs)[ask.text]
        }

        // Nothing once the chapter's translation is deleted: what it was sent is not stored
        private suspend fun keep(answers: Map<Ask, String>) {
            if (job.stopped) return
            val entries = answers.mapKeys { (ask, _) -> ask.key }
            session.put(entries)
            fresh.getOrPut(session, ::mutableMapOf) += entries
            stored.add(answers.mapKeys { (ask, _) -> ask.text })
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
         * A unit's cache key: everything that decides its answer, the user's glossary terms it holds included. The
         * series, by what survives a reinstall (its source and address, as the storage folder finds it), since its
         * learned names reach the prompt and stay out of the key, so another series' answers would carry them, and
         * its content type, since a manga and a novel can share a source id and an address.
         */
        fun unitKey(spec: ChapterJobSpec, text: String): String = Hash.sha256(
            listOfNotNull(
                spec.chapter.series.storedType.name,
                spec.chapter.source,
                spec.chapter.seriesUrl,
                spec.engineKey,
                Hash.sha256(spec.prompt.orEmpty()),
                TranslationSegments.VERSION.toString(),
                spec.from,
                spec.to,
                Hash.sha256(text),
                GlossarySwap.keyPart(text, spec.terms, TranslationSegments.isSpaced(spec.from)),
                spec.epoch,
            ).joinToString("\u0000"),
        )
    }
}

/**
 * The names an engine met in [sent] texts, learned into [series]' glossary, insert-if-absent so a user's own entry and
 * an earlier learned one are never changed. None that is a spelling [terms] swapped in, which would come back as a
 * name of its own and shadow the entry, and none at all where more came back than [sent] texts could hold, a model
 * listing everything it saw.
 */
internal suspend fun GlossaryRepository.learnFound(
    series: EntryId,
    terms: List<GlossaryTerm>,
    found: List<LearnedName>,
    sent: Int,
) {
    val names = found.filter { name -> terms.none { it.target == name.source } }
    if (names.isEmpty() || names.size > maxOf(MAX_NAMES, sent)) return
    learn(series.storedType, series.rawId, names.map { GlossaryTerm(it.source, it.target, it.kind, learned = true) })
}

private const val MAX_NAMES = 20
