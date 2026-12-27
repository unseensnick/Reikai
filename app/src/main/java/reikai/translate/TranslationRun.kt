package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.domain.entry.EntryId
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.engine.ContextUnit
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.util.changedKeys
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** What a run is planned under, read once, so nothing re-reads a setting mid-run. */
data class RunPlan(
    /** The text job each part's units are sent through, its own units replaced by the part's. */
    val text: ChapterJobSpec,
    /** Already in the reading language (a rewrite), so never recorded as translated whole. */
    val inReadingLanguage: Boolean,
    /** The chapter's name goes in a request of its own; otherwise it rides along as one of the units. */
    val namesApart: Boolean,
    /**
     * What decides the parts' answers, so only runs answering alike share a part. Not the backup engine: a run joining
     * a part lends it its own backup ([TranslationRun]), so two runs apart only by that never read a part twice.
     */
    val key: String,
    /** The engine a part kept from before is shown as answered by, its answer's own engine not being kept. */
    val engine: String = text.engine.name,
    /** The engine asked to read the parts, null where none is. */
    val reader: TranslationEngine? = null,
    /** The engine asked for shorter lines as a part is applied, null where none is. */
    val shortens: TranslationEngine? = null,
) {
    /** Whether any engine asked for it charges. */
    val charges get() = listOfNotNull(text.engine, text.backup?.engine, reader).any { it.chargesPerUse }
}

/** A chapter of one content type as the parts a [TranslationRun] translates: a novel's text, a manga's pages. */
interface TranslationSubject<P, R> {
    val plan: RunPlan

    /** In reading order, each as it becomes readable. */
    val parts: Flow<P>

    /** How many parts the chapter has, so a run knows it saw them all. */
    val partCount: Int

    /** Whether [part] joins [group] in one [read], so a model is loaded once for them all; by default each is alone. */
    fun joins(group: List<P>, part: P): Boolean = false

    /** Whether [part] comes right after [before], so its units go with [before]'s and their answers as context. */
    fun follows(before: P, part: P): Boolean = false

    fun partId(part: P): String

    /**
     * Where [part] is in its chapter, whatever it is drawn under, which a tap remembers what it paid for by
     * ([TapRecord.at]): a changed font names a page anew, but its text is the question asked before.
     */
    fun place(part: P): String = partId(part)

    /** Holds what [parts] are read again from for a part job that may outlive this run; returns its release. */
    fun hold(): () -> Unit

    /**
     * [part]'s result when it needs no call: whole when its output is stored, failed when the storage cannot tell; null
     * when it is to be made. Also asked of a part another run made.
     */
    suspend fun kept(part: P): PartResult?

    /** Takes [part] as [by], the run that made it, has it where nothing could store it; false where it has none. */
    fun handed(part: P, by: TranslationSubject<*, *>): Boolean = false

    /** Told what [part] came to, once it is asked for or found to need asking; never of one [kept]. */
    fun ended(part: P, result: PartResult) = Unit

    /** One read per part, in order; a read that costs checks [gate] first. */
    suspend fun read(parts: List<P>, gate: SpendGate): List<PartRead<R>>

    /** What [read] sends to [RunPlan.text]'s engine. */
    fun units(read: R): List<String>

    /** The language [read]'s units are in: the plan's, unless the part shows its own. */
    fun from(read: R): String = plan.text.from

    /** Makes and keeps each part's output from its answers: each part's result as it now stands. */
    suspend fun apply(parts: List<Answered<P, R>>, gate: SpendGate): List<PartResult>
}

/** A part read, with what its units' answers came to, and what [ends] the run after it ([PartRead.Ok.ends]). */
class Answered<P, R>(val part: P, val read: R, val result: PartResult, val ends: ErrorCode? = null)

sealed interface PartRead<out R> {
    /**
     * [read], and why nothing more should be read after it: what cut it short, or an answer nothing could store, would
     * end every later part.
     */
    data class Ok<R>(val read: R, val ends: ErrorCode? = null) : PartRead<R>

    data class Failed(val code: ErrorCode?) : PartRead<Nothing>

    /** Not read, as it would have to be read anew for a caller who agreed to pay nothing ([SpendGate.keptOnly]). */
    data object NotAsked : PartRead<Nothing>
}

/** One part's answers by unit text, and whether it was answered whole. */
sealed interface PartResult {
    val answers: Map<String, String>

    /** Why the part was not answered whole, when the engine said. */
    val error: ErrorCode? get() = null

    /** Whether [error] is an answer cut off that its engine charged for, which Retry would pay for again. */
    val paidCutOff: Boolean get() = false

    data class Whole(override val answers: Map<String, String>, val engine: String) : PartResult

    data class Partial(
        override val answers: Map<String, String>,
        val reason: ChapterTranslationResult.Reason,
        override val error: ErrorCode? = null,
        /** [ChapterTranslationResult.Original.previous], shown and never counted. */
        val previous: Map<String, String> = emptyMap(),
        /** [ChapterTranslationResult.Original.beside]. */
        val beside: ErrorCode? = null,
        /** [ChapterTranslationResult.engine]. */
        val engine: String? = null,
        override val paidCutOff: Boolean = false,
    ) : PartResult

    /** [ofText] where a text engine failed the part though it was read, as asked for a page's shorter lines. */
    data class Failed(
        val code: ErrorCode?,
        val ofText: Boolean = false,
        override val paidCutOff: Boolean = false,
    ) : PartResult {
        override val answers: Map<String, String> get() = emptyMap()

        override val error: ErrorCode? get() = code
    }
}

/** A text job's result as one part's. */
fun ChapterTranslationResult.toPart(): PartResult = when (this) {
    is ChapterTranslationResult.Translated -> PartResult.Whole(translations, engine)
    is ChapterTranslationResult.Original ->
        PartResult.Partial(translations, reason, error, previous, beside, engine, paidCutOff)
}

/**
 * What a chapter's [parts] of its [expected] come to, one rule for the queue's outcome and a reader's status: translated
 * when every part is whole, else its original for the first reason in [SHORTFALLS] a part gives, with the error that
 * ranks first ([rank]), of two alike the earlier part's. A part failed outright, or never reached, counts as the engine
 * failing.
 */
fun chapterResultOf(
    parts: Collection<PartResult>,
    expected: Int,
): ChapterTranslationResult {
    val answers = buildMap { parts.forEach { putAll(it.answers) } }
    // Every engine that answered a part, once each, as a part answered by a backup names both
    val engines = parts.mapNotNull {
        when (it) {
            is PartResult.Whole -> it.engine
            is PartResult.Partial -> it.engine
            is PartResult.Failed -> null
        }
    }.flatMap { it.split(TranslationPlanning.BILLED_TOGETHER) }
        .filter(String::isNotEmpty).distinct().joinToString(TranslationPlanning.BILLED_TOGETHER)
    if (parts.size == expected && parts.all { it is PartResult.Whole }) {
        return ChapterTranslationResult.Translated(answers, engines)
    }
    val reasons = parts.mapNotNullTo(HashSet()) { (it as? PartResult.Partial)?.reason }
    val reason = SHORTFALLS.firstOrNull { it in reasons } ?: Reason.ENGINE_FAILED
    val named = parts.filter { it.error != null }.minByOrNull { it.rank }
    return ChapterTranslationResult.Original(
        reason,
        answers,
        named?.error,
        previous = buildMap {
            parts.forEach { putAll((it as? PartResult.Partial)?.previous.orEmpty()) }
        } - answers.keys,
        engine = engines.ifEmpty { null },
        paidCutOff = named?.paidCutOff == true,
    )
}

// One nothing could store before any other, as a caller stops paying on it; then what every later part would meet too,
// so no retry is spent on it; then an answer cut off that was paid for, which Retry would pay for again; then what the
// queue tries again on its own, free, which an answer of no use must not hide
private val PartResult.rank get() = when {
    error == ErrorCode.STORAGE_FAILED -> 0
    error in TranslationRun.FATAL -> 1
    paidCutOff -> 2
    error?.mayPass == true -> 3
    else -> 4
}

// Settings changed and stopped say the chapter runs again; a part left partly blank outranks one the engine failed
private val SHORTFALLS =
    listOf(Reason.SETTINGS_CHANGED, Reason.STOPPED, Reason.NOT_ASKED, Reason.INCOMPLETE, Reason.ENGINE_FAILED)

/** A run that ended a chapter of [series] whole, [at] which moment by [Tap.tick]. */
data class WholeRun(val series: EntryId, val at: Long)

/**
 * [parts] by part id, in the order the run came to them; [name] is the chapter's name translated, for a chapter recorded
 * finished only.
 */
data class RunResult(val parts: Map<String, PartResult>, val name: String?)

/** A run's parts done of [parts], and the units done of [units] across the parts in flight. */
data class RunProgress(val partsDone: Int, val parts: Int, val unitsDone: Int, val units: Int)

/**
 * Whether a part's paid work may go on: checked before each call that costs, so it stops once nobody wants it. Put in
 * the coroutine context of an engine call, it is checked again before each request
 * [reikai.translate.engine.TranslationHttp] sends, since one call can send several (its batches).
 */
class SpendGate(
    val isOpen: () -> Boolean,
    /**
     * Whether only what is kept may be used: a caller who agreed to pay nothing, for whom a part is drawn from what it
     * read before but nothing is read anew, even for free.
     */
    val keptOnly: Boolean = false,
    /** Told that an answer could be kept nowhere, so the taps that paid for it pay for no other run ([Tap.unstored]). */
    val unstored: () -> Unit = {},
    /** Waited on before each check, so nothing is sent while a caller finds out whether its plan still stands. */
    val held: suspend () -> Unit = {},
    /** What the taps this work is done for paid for to no use, read before each paid request and told after it. */
    val record: TapRecord = TapRecord.None,
    /** Whether a request to this engine may be paid for: free, or agreed to by a caller who still wants it. */
    val mayPay: (TranslationEngine) -> Boolean,
) : AbstractCoroutineContextElement(SpendGate) {
    suspend fun check() {
        held()
        if (!isOpen()) throw Stopped()
    }

    /** As [check], and refused unless [engine] is free, or a caller agreed to pay it under a tap that did not stop it. */
    suspend fun check(engine: TranslationEngine) {
        check()
        // Kept only asks no engine at all, a free one included: what was answered before is all it uses
        if (keptOnly || (engine.chargesPerUse && !mayPay(engine))) throw Stopped(notAgreed = true)
        if (refusal(engine) != null) throw Stopped(cutOff = true)
    }

    /** Why [engine] is not sent [question], or anything where null, again; null for a free one ([TapRecord]). */
    fun refusal(engine: TranslationEngine, question: String? = null) =
        if (engine.chargesPerUse) record.refusal(engine, question) else null

    /** [engine] answered [questions] to no use, which is remembered where it charges. */
    suspend fun unusable(engine: TranslationEngine, questions: Map<String, Unusable>) {
        if (engine.chargesPerUse && questions.isNotEmpty()) record.unusable(engine, questions)
    }

    /** [engine] failed with [error]: a refused key, as it would be for every chapter, tells the taps paying it so. */
    fun failed(engine: TranslationEngine, error: ErrorCode) {
        if (engine.chargesPerUse && error in KEY_REFUSED) record.taps.forEach(Tap::keyRefused)
    }

    /** This gate for work whose answers count by [record]. */
    fun with(record: TapRecord) = SpendGate(isOpen, keptOnly, unstored, held, record, mayPay)

    companion object Key : CoroutineContext.Key<SpendGate> {
        private val KEY_REFUSED = setOf(ErrorCode.API_KEY_INVALID, ErrorCode.API_KEY_MISSING)
    }
}

/**
 * Translates a chapter of either type as its parts, the one place a chapter is recorded translated whole. A part in
 * flight is joined, with its callers, by any run answering alike, so two callers never pay for one part; it stops at
 * its next paid call once none of them wants it. A caller that may not pay reads nothing anew: it gets the parts kept,
 * what the text jobs stored, and parts drawn again from what they read before. A rate limit, a refused key, or every
 * text engine stopped by its [TapRecord] end the rest of its own run. A group of parts is read and answered
 * while the group before it is applied, so a page's model requests are out while the page before is drawn.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationRun(
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val translator: ChapterTranslator,
    private val storage: TranslationStorage,
    private val names: ChapterNameTranslation,
) {
    private val jobs = mutableMapOf<String, PartJob>()

    // Each chapter's runs in the order they began, so one ending first leaves the other's showing
    private val tallies = MutableStateFlow(emptyMap<ChapterKey, List<Tally>>())

    // The text jobs in flight, by job key, to the chapter whose part sent them
    private val texts = MutableStateFlow(emptyMap<String, ChapterKey>())

    // Each chapter recorded translated whole since the process began, to how many times it was
    private val finishes = MutableStateFlow(emptyMap<ChapterKey, Int>())

    /** Each chapter newly recorded translated whole, whichever caller ran it, for a reader showing it short of that. */
    val finished: Flow<ChapterKey> = finishes.changedKeys()

    // Each chapter a run of ended whole and stood since the process began, by its last such run
    private val wholes = MutableStateFlow(emptyMap<Pair<ChapterKey, String>, StoodWhole>())

    /**
     * Each chapter a run ended whole, with the language it was translated into, new to the record or not, unless its
     * translation was deleted or renewed meanwhile: for the queue, whose failed entry for it is then done with. A
     * rewrite records nothing, so [finished] misses it. All since the process began, as an export can end one before
     * anything made the queue. It says when to look, and [wholeRun] whether that still stands.
     */
    val whole: Flow<Pair<ChapterKey, String>> = wholes.changedKeys(since = emptyMap())

    private class StoodWhole(val chapter: TranslatedChapter, val stamp: Long, val session: Any, val run: WholeRun)

    /**
     * The last run since the process began that ended [chapter] whole into [to], null where none did or its translation
     * was deleted or given Translate again since. Read from memory, so a caller may ask it under a lock.
     */
    fun wholeRun(chapter: ChapterKey, to: String): WholeRun? = wholes.value[chapter to to]
        ?.takeIf { it.session === storage.session() && !storage.isEnded(it.chapter, it.stamp) }?.run

    // [session] is the storage's as it began, and [by] the run that began it: once Clear translations ended the one or a
    // verb the other, a run starts a part of its own. A part outlives its run's callers, so [stop] may not find [by].
    // [subject] is that run's, which has the part's output where nothing could store it
    private class PartJob(
        val session: TranslationStorage.Session,
        val by: Running,
        val subject: TranslationSubject<*, *>,
    ) {
        val callers = mutableSetOf<TranslationCaller>()

        // What its group went without, set as the group starts, under [jobs] as the part is put there
        lateinit var record: SharedRecord

        // What its callers came under, kept past a caller that left while its answer was out
        val consents = mutableSetOf<Consent>()

        // Under [jobs]: how many callers joined, so a verdict on its callers knows whether one came meanwhile; and the
        // backup engine each caller's plan names, lent only while that caller still wants the part
        var joins = 0
        val backups = mutableMapOf<TranslationCaller, ChapterJobSpec>()

        // Done once its read and text are, with whether a part of its work ended the run there
        val read = CompletableDeferred<Boolean>()

        // Given by the run that started it once the group before is applied, so groups are applied in order
        val turn = CompletableDeferred<Unit>()
        val result = CompletableDeferred<PartResult>()
    }

    // Under [jobs]: the runs of each plan, by key, and those [stop] ended, which a plan made after it never joins
    private class Running(val chapter: TranslatedChapter, val stamp: Long) {
        var runs = 0
    }
    private val running = mutableMapOf<String, Running>()
    private val stopped = mutableSetOf<Running>()

    // One planned before what ended its chapter's translation is over too, though it began after [stop]
    private fun isOver(running: Running) = running in stopped || storage.isEnded(running.chapter, running.stamp)

    // A run already over goes apart, or the next one of the same plan key would be over with it
    private fun enter(plan: RunPlan) = synchronized(jobs) {
        val own = Running(plan.text.chapter, plan.text.stamp)
        val shared = if (isOver(own)) own else running.getOrPut(plan.key) { own }
        shared.also { it.runs++ }
    }

    /**
     * Stops every run begun before of each chapter [reaches], as its translation is renewed or deleted, so a manga page
     * read goes no further whatever its callers want: each part pays for nothing more from its next paid call, those
     * not yet started included. A run planned after starts its own parts, though its plan's key is the same, since
     * answers are keyed by what was sent. Their text jobs are [ChapterTranslator.stop]ped beside this.
     */
    fun stop(reaches: (TranslatedChapter) -> Boolean) = synchronized(jobs) {
        val ended = running.filterValues { reaches(it.chapter) }
        stopped += ended.values
        running -= ended.keys
    }

    // The run that wrote it, so a run only ever changes or removes its own
    private class Tally(val owner: Any, val done: Int, val parts: Int)

    /** The [KeptNote]s of [text]'s chapter ([TranslationStorage.Session.notes]). */
    suspend fun notesOf(text: ChapterJobSpec) = storage.session().notes(text.chapter, text.to)

    /** Whether [text]'s chapter is recorded translated whole. */
    suspend fun isFinished(text: ChapterJobSpec) = storage.isFinished(text)

    /** How far [chapter]'s run has got, null while none runs. */
    fun progress(chapter: ChapterKey): Flow<RunProgress?> =
        combine(tallies, texts, translator.progress) { tallies, texts, units ->
            tallies[chapter]?.lastOrNull()?.let { tally ->
                val inFlight = texts.filterValues { it == chapter }.keys.mapNotNull { units[it] }
                RunProgress(tally.done, tally.parts, inFlight.sumOf { it.done }, inFlight.sumOf { it.total })
            }
        }.distinctUntilChanged()

    suspend fun <P, R> run(subject: TranslationSubject<P, R>, by: TranslationCaller): RunResult {
        val plan = subject.plan
        val chapter = plan.text.chapter
        // Taken before the work, so a Clear translations during it drops the record with the rest
        val session = storage.session()
        val place = session.placeOf(chapter)
        val agreed = by.consent as? Consent.Agreed
        val spent = agreed?.tap?.let { session.spent(chapter, plan.text.to, it) }
        val caller = if (spent == null) by else by.with(agreed.with(spent))
        val owner = Any()
        val runningAs = enter(plan)
        tallies.update { it + (chapter.key to it[chapter.key].orEmpty() + Tally(owner, 0, subject.partCount)) }
        val results = ConcurrentHashMap<String, PartResult>()
        // Each part's id as it comes, as [results] keeps no order; read once the run's work has ended
        val order = mutableListOf<String>()
        val previous = AtomicReference<Pair<P, List<ContextUnit>>?>()
        fun report() = tallies.update { all ->
            all.withOwn(chapter.key, owner) { Tally(owner, results.size, it.parts) }
        }
        // A text engine on the phone has no wait to hide, and answered beside a draw would hold its model beside one
        val readsAhead = listOfNotNull(plan.text, plan.text.backup).none { it.engine.isOffline }
        try {
            coroutineScope {
                val queue = Channel<P>(Channel.UNLIMITED)
                // Kept parts are counted as they come, so a group in flight never holds them back
                launch {
                    subject.parts.collect { part ->
                        order += subject.partId(part)
                        val settled = subject.kept(part)
                        if (settled != null) {
                            results[subject.partId(part)] = settled
                            report()
                        } else {
                            queue.send(part)
                        }
                    }
                    queue.close()
                }
                val fatal = AtomicReference<ErrorCode?>()
                // The group being applied, which the next one is read beside
                var applying: Job? = null
                // A part that would not join the group before it starts the next one
                var carried: P? = null
                while (true) {
                    val first = carried ?: queue.receiveCatching().getOrNull() ?: break
                    carried = null
                    val group = mutableListOf<P>()
                    var next: P? = first
                    while (next != null) {
                        val ended = fatal.get()
                        when {
                            ended != null -> results[subject.partId(next)] =
                                PartResult.Failed(ended, paidCutOff = ended == ErrorCode.CUT_OFF)
                            group.isEmpty() || subject.joins(group, next) -> group += next
                            else -> {
                                carried = next
                                break
                            }
                        }
                        next = queue.tryReceive().getOrNull()
                    }
                    report()
                    if (group.isEmpty()) continue
                    // Whether the group's read and text ended with a part that ends the run
                    val read = CompletableDeferred<Boolean>()
                    val before = applying
                    applying = launch {
                        try {
                            // Applied only once the group before is, so two groups are never drawn at once
                            val answered = translate(subject, runningAs, group, caller, previous, { before?.join() }) {
                                read.complete(it)
                            }
                            group.zip(answered).forEach { (part, result) ->
                                results[subject.partId(part)] = result
                                subject.ended(part, result)
                            }
                            answered.firstNotNullOfOrNull { fatalOf(it, plan, caller) }
                                ?.let { fatal.compareAndSet(null, it) }
                            report()
                        } finally {
                            read.complete(false)
                        }
                    }
                    // The next group is read while this one is applied, never further ahead, unless an engine on the
                    // phone answers its text or this one's read already ended the run
                    if (read.await() || !readsAhead) applying.join()
                    before?.join()
                }
            }
        } finally {
            tallies.update { it.withOwn(chapter.key, owner) { null } }
            synchronized(jobs) {
                if (--runningAs.runs == 0) {
                    if (running[plan.key] === runningAs) running -= plan.key
                    stopped -= runningAs
                }
            }
        }
        val ended = order.associateWith(results::getValue)
        val whole = order.size == subject.partCount && ended.values.all { it is PartResult.Whole }
        // A chapter in the reading language (a rewrite, a cleaned scanlation) records nothing finished, but made whole it
        // ends a Translate again mark all the same, or its earlier paid rewrites would be asked again
        if (whole && plan.inReadingLanguage && session.endRenewal(chapter, plan.text.to, plan.text.stamp)) {
            finishes.update { it + (chapter.key to (it[chapter.key] ?: 0) + 1) }
        }
        if (!whole || plan.inReadingLanguage) {
            if (whole) endedWhole(plan.text, session)
            // One left halfway carries on under its tap, as does one with a part no engine answered
            val answered = order.size == subject.partCount && ended.values.none { it.mayCarryOn }
            // Nor does one end that only free engines were asked for, which are asked again as it is opened
            if (!whole && answered && plan.charges && caller.wanted()) {
                val short = chapterResultOf(ended.values, subject.partCount)
                val error = (short as? ChapterTranslationResult.Original)?.error
                agreed?.tap?.let {
                    it.close(place, error)
                    spent?.close(it, error)
                }
            }
            return RunResult(ended, name = null)
        }
        val name = nameOf(plan, ended.values, caller)
        // Announced only when new, or a reader drawing a finished chapter again would announce it again, and again
        if (session.finish(chapter, plan.text.to, name, plan.text.stamp)) {
            finishes.update { it + (chapter.key to (it[chapter.key] ?: 0) + 1) }
        }
        endedWhole(plan.text, session)
        return RunResult(ended, name = name)
    }

    private fun endedWhole(text: ChapterJobSpec, session: TranslationStorage.Session) {
        if (session !== storage.session() || storage.isEnded(text.chapter, text.stamp)) return
        storage.taps.over(listOf(text.chapter.key))
        val run = WholeRun(text.chapter.series, Tap.tick())
        wholes.update { it + (text.chapter.key to text.to to StoodWhole(text.chapter, text.stamp, session, run)) }
    }

    private fun Map<ChapterKey, List<Tally>>.withOwn(key: ChapterKey, owner: Any, change: (Tally) -> Tally?) =
        when (val runs = this[key]) {
            null -> this
            else -> runs.mapNotNull { if (it.owner === owner) change(it) else it }
                .let { if (it.isEmpty()) this - key else this + (key to it) }
        }

    // A label, never a part: a name that fails records the chapter without one
    private suspend fun nameOf(plan: RunPlan, results: Collection<PartResult>, caller: TranslationCaller): String? {
        val chapter = plan.text.chapter
        if (plan.namesApart) {
            return names.translate(chapter, plan.text.from, plan.text.to, caller)
        }
        val name = chapter.nameLine
        return results.firstNotNullOfOrNull { it.answers[name] }?.let { ChapterNameTranslation.shown(name, it) }
    }

    private suspend fun <P, R> translate(
        subject: TranslationSubject<P, R>,
        runningAs: Running,
        group: List<P>,
        caller: TranslationCaller,
        previous: AtomicReference<Pair<P, List<ContextUnit>>?>,
        turn: suspend () -> Unit,
        read: (ending: Boolean) -> Unit,
    ): List<PartResult> {
        if (!caller.canTranslate) {
            // Open while wanted, so a page read before is drawn again after a draw change, which costs nothing. A run planned
            // before its translation ended but begun after may go on too: it asks for nothing and finds none of the old
            return work(
                subject,
                group,
                SpendGate({ caller.wanted() && synchronized(jobs) { runningAs !in stopped } }, keptOnly = true) {
                    false
                },
                caller,
                previous,
                { subject.plan.text.backup },
            ) { ending ->
                read(ending)
                turn()
            }
        }
        val keys = group.map { "${subject.plan.key}|${subject.partId(it)}" }
        lateinit var started: Set<String>
        val own = synchronized(jobs) {
            // Over, it takes no part's place, or a run planned since would lose the one it paid for to a part that only ends
            if (isOver(runningAs)) return group.map { PartResult.Partial(emptyMap(), Reason.STOPPED) }
            val session = storage.session()
            val fresh = keys.filter { key -> jobs[key].let { it == null || it.session !== session || isOver(it.by) } }
                .associateWith { PartJob(session, runningAs, subject) }
            jobs += fresh
            started = fresh.keys
            if (fresh.isNotEmpty()) {
                start(
                    subject,
                    runningAs,
                    group.filterIndexed { i, _ ->
                        keys[i] in fresh
                    },
                    fresh,
                    previous,
                )
            }
            keys.map {
                jobs.getValue(it).also { job ->
                    job.callers += caller
                    job.consents += caller.consent
                    job.joins++
                    subject.plan.text.backup?.let { job.backups[caller] = it }
                }
            }
        }
        // The parts this run started wait on its turn to be applied; a part joined goes in its own run's turn
        val mine = keys.indices.filter { keys[it] in started }.map(own::get)
        val results = try {
            read(own.map { it.read.await() }.any { it })
            turn()
            mine.forEach { it.turn.complete(Unit) }
            own.map { it.result.await() }
        } finally {
            // A run let go hands its parts on, so they end rather than wait on a turn nobody gives them
            mine.forEach { it.turn.complete(Unit) }
            synchronized(jobs) {
                own.forEach {
                    it.callers -= caller
                    it.backups -= caller
                }
            }
        }
        // A part joined was made through the run that started it, so this subject takes its output, whole or not
        group.forEachIndexed { i, part ->
            if (keys[i] !in started && !subject.handed(part, own[i].subject)) subject.kept(part)
        }
        // One joined that went without an answer is asked again while this caller's tap allows it, now that the run that
        // made it let it go: a tap there when the answer came has it recorded, one made since asks once
        val left = group.indices.filter {
            keys[it] !in started && results[it].isShortOfReply && own[it].record.leaves(caller)
        }
        if (left.isEmpty()) return results
        val anew = translate(subject, runningAs, left.map(group::get), caller, previous, turn, read)
        return results.toMutableList().also { left.zip(anew).forEach { (i, result) -> it[i] = result } }
    }

    private fun <P, R> start(
        subject: TranslationSubject<P, R>,
        runningAs: Running,
        parts: List<P>,
        own: Map<String, PartJob>,
        previous: AtomicReference<Pair<P, List<ContextUnit>>?>,
    ) {
        val record = SharedRecord(
            { synchronized(jobs) { own.values.flatMap { it.callers } } },
            { synchronized(jobs) { own.values.flatMap { it.consents } } },
        )
        own.values.forEach { it.record = record }

        // A shared part pays an engine for any caller still wanting it that agreed to that engine
        val gate = SpendGate(
            { anyCaller(runningAs, own) { it.wanted() } },
            unstored = {
                synchronized(jobs) { own.values.flatMap { it.consents } }.forEach(Consent::unstored)
            },
            held = { synchronized(jobs) { own.values.flatMap { it.callers } }.forEach { it.held() } },
            record = record,
        ) { engine -> anyCaller(runningAs, own) { it.mayPay(engine) } }
        // Read outside the lock, as a caller's checks take locks of their own
        val backup = {
            val lent = synchronized(jobs) { own.values.flatMap { it.backups.entries.map { (by, spec) -> by to spec } } }
            lent.firstOrNull { (by, _) -> by.wanted() }?.second
        }
        // Released when the job ends, even one cancelled before it starts, since other runs may join it after this one
        val release = subject.hold()
        appScope.launch {
            try {
                val caller = TranslationCaller(Consent.Shared(gate), gate.held, gate.isOpen)
                val results = work(subject, parts, gate, caller, previous, backup) { ending ->
                    own.values.forEach { it.read.complete(ending) }
                    own.values.forEach { it.turn.await() }
                }
                // Out of the map before its results, so a run arriving now starts a part of its own
                leave(own)
                own.values.zip(results).forEach { (job, result) -> job.result.complete(result) }
            } catch (e: Throwable) {
                // Every caller gets the failure rather than waiting on a part that is gone, an error included
                own.values.forEach { it.result.completeExceptionally(e) }
                if (e !is Exception || e is CancellationException) throw e
            } finally {
                own.values.forEach { it.read.complete(false) }
                leave(own)
            }
        }.invokeOnCompletion { release() }
    }

    private fun leave(own: Map<String, PartJob>) =
        synchronized(jobs) { own.forEach { (key, job) -> if (jobs[key] === job) jobs -= key } }

    /**
     * Whether a caller of [own] passes [test], read outside the lock as a caller's checks take locks of their own. None
     * passing ends the parts, so they leave the map at once, unless a caller joined while they were read: that one is
     * read too, rather than handed an end it did not cause. Every false verdict here ends the parts.
     */
    private fun anyCaller(
        runningAs: Running,
        own: Map<String, PartJob>,
        test: (TranslationCaller) -> Boolean,
    ): Boolean {
        while (true) {
            val (callers, joins) = synchronized(jobs) {
                val callers = if (isOver(runningAs)) emptyList() else own.values.flatMap { it.callers }
                callers to own.values.sumOf { it.joins }
            }
            if (callers.any(test)) return true
            if (synchronized(jobs) {
                    (own.values.sumOf { it.joins } == joins).also { if (it) leave(own) }
                }
            ) {
                return false
            }
        }
    }

    private suspend fun <P, R> work(
        subject: TranslationSubject<P, R>,
        parts: List<P>,
        gate: SpendGate,
        caller: TranslationCaller,
        previous: AtomicReference<Pair<P, List<ContextUnit>>?>,
        backup: () -> ChapterJobSpec?,
        // Told when the parts are read and answered, then returns once they may be applied
        read: suspend (ending: Boolean) -> Unit,
    ): List<PartResult> {
        val reads = try {
            subject.read(parts, gate)
        } catch (e: Stopped) {
            val reason = if (caller.canTranslate && !e.notAgreed) Reason.STOPPED else Reason.NOT_ASKED
            return parts.map { PartResult.Partial(emptyMap(), reason) }
        }
        // One part at a time, so each reads the answers of the part before it; only its lines are held, not its read,
        // which for a page holds a mask of the whole page. Nothing is asked after an answer nothing could store
        var full = false
        val answered = parts.zip(reads).mapNotNull { (part, read) ->
            (read as? PartRead.Ok)?.let {
                full = full || it.ends == ErrorCode.STORAGE_FAILED
                val ends = if (full) ErrorCode.STORAGE_FAILED else it.ends
                val asker = if (full) caller.with(Consent.KeptOnly) else caller
                val lead = previous.get()?.takeIf { (before) -> subject.follows(before, part) }?.second.orEmpty()
                val units = subject.units(it.read)
                val from = subject.from(it.read)
                val result = text(
                    subject.plan,
                    subject.place(part),
                    units,
                    lead,
                    from,
                    asker,
                    backup(),
                ).let { result ->
                    // Unasked for that alone, so it ends the run as that
                    if (full && (result as? PartResult.Partial)?.reason == Reason.NOT_ASKED) {
                        PartResult.Partial(result.answers, Reason.ENGINE_FAILED, ErrorCode.STORAGE_FAILED)
                    } else {
                        result
                    }
                }
                full = full || result.error == ErrorCode.STORAGE_FAILED
                previous.set(part to leadOf(units, result))
                Answered(part, it.read, result, ends)
            }
        }
        read(
            reads.any { (it as? PartRead.Failed)?.code in FATAL || (it as? PartRead.Ok)?.ends in FATAL } ||
                answered.any { fatalOf(it.result, subject.plan, caller) != null },
        )
        // A page's shorter lines are asked as it is applied
        val applied = subject.apply(answered, gate.with(gate.record.ofSideRequests())).iterator()
        return reads.map { read ->
            when (read) {
                is PartRead.Failed -> PartResult.Failed(read.code).by(subject.plan)
                PartRead.NotAsked -> PartResult.Partial(emptyMap(), Reason.NOT_ASKED)
                is PartRead.Ok -> applied.next().by(subject.plan)
            }
        }
    }

    // This, told whether the engine of [plan] that cut it off charges; a text job's own result says so itself
    private fun PartResult.by(plan: RunPlan): PartResult {
        if (this !is PartResult.Failed || code != ErrorCode.CUT_OFF) return this
        return copy(paidCutOff = (if (ofText) plan.shortens else plan.reader)?.chargesPerUse == true)
    }

    // Short for want of a usable answer, which another tap may ask for, rather than for a failure or a stop
    private val PartResult.isShortOfReply
        get() = error?.isReply ?: (this is PartResult.Partial && reason == Reason.INCOMPLETE)

    // Short for something besides an answer of no use, which costs nothing to ask again
    private val PartResult.mayCarryOn
        get() = this !is PartResult.Whole && (!isShortOfReply || (this as? PartResult.Partial)?.beside != null)

    // A unit answered through its plain runs has a blank answer, so it goes as text alone, as in the text job's own
    private fun leadOf(units: List<String>, result: PartResult) =
        units.map { ContextUnit.of(it, result.answers[it]) }

    private suspend fun text(
        plan: RunPlan,
        part: String,
        units: List<String>,
        lead: List<ContextUnit>,
        from: String,
        caller: TranslationCaller,
        backup: ChapterJobSpec?,
    ): PartResult {
        val spec = plan.text.copy(
            units = units,
            lead = lead,
            from = from,
            part = part,
            backup = backup?.copy(units = units, lead = lead, from = from, part = part),
        )
        val keys = listOfNotNull(spec, spec.backup).map { it.jobKey }
        texts.update { it + keys.associateWith { spec.chapter.key } }
        val result = try {
            translator.translate(spec, caller)
        } finally {
            texts.update { it - keys.toSet() }
        }
        return result.toPart()
    }

    // A page cut off ends that page alone while an engine is left to ask: ending the run there, no page after it would
    // ever be reached, as Retry reads it from the start
    private fun fatalOf(result: PartResult, plan: RunPlan, caller: TranslationCaller): ErrorCode? {
        val engines = listOfNotNull(plan.text, plan.text.backup).map { it.engine }
        val spent = engines.none { !it.chargesPerUse || caller.consent.record.refusal(it) == null }
        // A question about a page's images cut off is no word on the text engine, which still reads images once stopped
        val ofText = (result as? PartResult.Failed)?.ofText != false
        return result.error?.takeIf { it in FATAL || (spent && ofText && it == ErrorCode.CUT_OFF) }
    }

    internal companion object {
        // Every later part would meet the same refusal, and each refusal may still be billed or count against a limit
        val FATAL = setOf(
            ErrorCode.RATE_LIMITED,
            ErrorCode.QUOTA_EXCEEDED,
            ErrorCode.API_KEY_INVALID,
            ErrorCode.API_KEY_MISSING,
            // Read again, a later part would be paid for with nowhere to keep it
            ErrorCode.STORAGE_FAILED,
        )
    }
}
