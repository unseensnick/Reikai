// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/TranslationService.kt: the queue of
// chapters to pre-translate, its pause, and the queue saved across restarts (TranslationStore).
package reikai.translate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.engine.logTranslationFailure
import reikai.util.mapState
import tachiyomi.core.common.util.system.logcat
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** A chapter in the background queue: the series it belongs to, its place in that series' reading order, and where it is. */
@Serializable
data class QueueEntry(
    /** Its place in queuing order, which picks the series translated first. */
    val id: Long,
    val seriesId: Long,
    val chapterId: Long,
    val sourceOrder: Long,
    val type: StoredType = StoredType.NOVELS,
    /**
     * The charging engines a tap agreed to pay ([Payees.joined]), which alone may translate it; null when no tap
     * agreed to one, so it is held while any engine its plan uses charges. A free tap agrees to no engine a later
     * switch picks. Saved under a name of its own: the older field named engines by name, which a changed model or key
     * kept agreed, so a file written before is read as asked by no tap and waits for one, never dropped.
     */
    @SerialName("agreed")
    val asked: String? = null,
    val state: QueueState = QueueState.Queued,
    /**
     * Whether it was asked for under a source chip, so this chapter alone is translated and paid for; else a merged row
     * is translated as the copy its reader opens ([QueueSubject.translatedAs]). Missing from a file saved before, and
     * passed over by a version that does not know it, which both read the row as the second.
     */
    val ownCopy: Boolean = false,
    /**
     * The tap [asked] is, null with none: one mark for this queue and every reader that runs the chapter under it, so
     * what nothing could store is paid for once between them ([Tap.unstored]). Never saved: a chapter whose tap is spent is saved as asked by none.
     */
    @Transient val tap: Tap? = null,
) {
    val series: EntryId get() = EntryId.of(type, seriesId)
    val key: ChapterKey get() = ChapterKey(type, chapterId)

    /** What [asked] agreed to pay, as consent compares it. */
    val agreed: Payees? get() = asked?.let(::Payees)

    /** [agreed] with its [tap], as a reader is given it. */
    val ask: TapAsk? get() = tap?.let { tap -> agreed?.let { TapAsk(it, tap) } }
}

/** Where a queued chapter is. Only [Failed] is saved as itself; the rest load as [Queued], to be planned again. */
@Serializable
sealed interface QueueState {
    @Serializable
    @SerialName("queued")
    data object Queued : QueueState

    /**
     * Being translated by [run], which only that run settles; [stopping] once taken off the queue, until the run ends
     * or a queuing takes it back.
     */
    @Serializable
    @SerialName("running")
    data class Running(val run: Long, val stopping: Boolean = false) : QueueState

    @Serializable
    @SerialName("held")
    data class Held(val reason: HoldReason) : QueueState

    /**
     * Not translated, kept listed and skipped until retried or queued again. Saved by the code's name, so one a later
     * version drops reads as unknown rather than losing the entry; null when part of it was left with no reason.
     */
    @Serializable
    @SerialName("failed")
    data class Failed(@SerialName("code") val name: String?) : QueueState {
        val code: ErrorCode? get() = name?.let { name ->
            ErrorCode.entries.firstOrNull { it.name == name }
                ?: ErrorCode.UNKNOWN
        }

        companion object {
            fun of(code: ErrorCode?) = Failed(code?.name)
        }
    }
}

/** Where the queue is kept across restarts. */
interface TranslationQueueStore {
    /** The saved queue, empty when there is none; null while it could not be read, so nothing may be saved over it. */
    suspend fun load(): List<QueueEntry>?

    /** True once [entries] are saved whole. */
    suspend fun save(entries: List<QueueEntry>): Boolean
}

/** What the user is told as a [TranslationQueue.run] ends. */
sealed interface RunEnd {
    /** It paused by itself with [left] chapters to translate, an engine having run away or, [isFull], nowhere to keep more. */
    data class Paused(val left: Int, val isFull: Boolean) : RunEnd

    /** [count] chapters failed during it; [canRetry] unless it is paused, when trying them again starts nothing. */
    data class Failed(val count: Int, val canRetry: Boolean) : RunEnd
}

/**
 * The background queue: chapters to translate ahead of reading, which pre-translation on download and the Translate
 * actions fill, and nothing interactive waits on (an opened chapter joins its chapter's job directly). Each chapter is
 * one [QueueEntry], planned through its type's [QueueSubject] under the settings current when it starts; a setting
 * changed mid-chapter holds its next request while it is planned again, and only one that decides other answers
 * ([QueuePlan.Run.key]) stops the old job and starts the new one. Enqueueing never unpauses and never
 * starts a paused queue; [run] is the foreground job's body and returns once no entry is runnable and none is running.
 */
class TranslationQueue(
    subjects: List<QueueSubject>,
    private val store: TranslationQueueStore,
    private val pausedFlag: MutableStateFlow<Boolean>,
    /** Whether what paused it is an engine that ran away, kept with [pausedFlag] and meaning nothing unless paused. */
    private val runawayFlag: MutableStateFlow<Boolean>,
    /** Where the queue is saved from, behind the edits, so a burst of them writes the file once. */
    private val saveScope: CoroutineScope,
    private val engines: EngineSelection,
    /** The engines of the roles that charge now, null when none does; one no tap agreed to holds a chapter. */
    private val payees: (Set<EngineRole>) -> Payees?,
    /** Translation's switch; off holds every queued chapter, of every type. */
    private val isOn: () -> Boolean,
    /** Counts every change to a setting that may decide a series' answers; a running chapter then checks its plan. */
    private val settingsVersion: (EntryId) -> Long,
    /** How many chapters [run] translates at once, read each time it takes one. */
    private val parallel: () -> Int,
    /** The last run that translated a chapter whole, by whoever ran it, null once that no longer stands. */
    private val wholeRun: (ChapterKey) -> WholeRun?,
    /** What was deleted and when, which ends what a running chapter's tap agreed to. */
    private val taps: TranslationTaps,
    /** Forgets what chapters were paid for to no use, saved as they are tapped, so a kill before they run keeps it. */
    private val forgetSpent: suspend (Collection<CachedChapter>) -> Unit,
    /** Starts the foreground job, which calls [run]. */
    private val startJob: () -> Unit,
) {
    private val subjects = subjects.associateBy { it.type }
    private val lock = Mutex()
    private val runner = Mutex()
    private var loaded = false
    private var nextId = 0L

    // Under [lock]: the last run token given, so a run settles only its own turn at a chapter
    private var runs = 0L

    // Under [lock]: whether a job has been started and its run has not yet ended, so a change needs no job of its own
    private var jobDue = false

    // Under [lock]: chapters that failed since the current run began, which its end tells the user about
    private val newFailures = mutableSetOf<ChapterKey>()

    // Under [lock]: when each chapter's last run here began, by [Tap.tick], as what it failed of may be finished since
    private val beganAt = mutableMapOf<ChapterKey, Long>()

    // Under [lock]: the merged copy a chapter was last [finished] as, where that is another of its series', and the run
    // that finished it
    private val finishedAs = mutableMapOf<ChapterKey, Pair<ChapterKey, WholeRun>>()

    // Under [lock]: what the last [clear] took off, in its order, as [undoClear] puts it back. A chapter then being
    // translated is kept here as its run leaves it, so one that finished meanwhile is not queued to be paid for again
    private var cleared = emptyMap<ChapterKey, QueueEntry>()

    // Under [lock]: whether that [clear] ended a runaway's pause, which its Undo puts back
    private var clearedRunaway = false
    private var unsaved: List<QueueEntry>? = null
    private var saver: Job? = null

    // Held by each save from what it reads to its end, so none lands after a newer one
    private val saving = Mutex()

    // Each chapter has a tap of its own, so an engine cutting off one answer in each of them is counted here
    private val cutOffs = CutOffs(::ranAway)

    // The tap whose answer paused the queue: its chapter goes on to its end, as its engine is asked nothing more for it
    @Volatile private var ending: Tap? = null

    // Every chapter once, in queuing order; written only under [lock], and every list below is a view of it
    private val entries = MutableStateFlow<Map<ChapterKey, QueueEntry>>(emptyMap())

    /** The chapters still to translate, running and held ones among them, a failed one or one taken off not. */
    val queued: StateFlow<List<QueueEntry>> = entries.mapState { all -> all.values.filter { it.isQueued } }

    /** The chapters that could not be translated, each kept until it is retried or removed. */
    val failed: StateFlow<List<QueueEntry>> = entries.mapState { all ->
        all.values.filter { it.state is QueueState.Failed }
    }

    /**
     * The tap on each chapter the queue still holds to translate, and the engine it agreed to pay, which an open reader
     * counts as asked for on that engine ([AskedChapters]); a failed one or one taken off is no longer asked.
     */
    val asked: StateFlow<Map<ChapterKey, TapAsk>> = entries.mapState { all ->
        all.values.filter { it.isQueued }.mapNotNull { entry -> entry.ask?.let { entry.key to it } }.toMap()
    }

    /** The chapters being translated now. */
    val running: StateFlow<Set<ChapterKey>> =
        entries.mapState { all -> all.values.filter { it.state is QueueState.Running }.mapTo(HashSet()) { it.key } }

    val paused: StateFlow<Boolean> get() = pausedFlag

    /** Whether it is paused because an engine that charges ran past its length limit twice in a row. */
    val stoppedRunaway: Flow<Boolean> = combine(pausedFlag, runawayFlag) { paused, ranAway -> paused && ranAway }

    /** Whether the last save of the queue failed, until one lands; it is tried again, less often each time. */
    val notSaved: StateFlow<Boolean>
        field = MutableStateFlow(false)

    /** How many chapters the current or last [run] translated whole; one removed, cleared or failed is not counted. */
    val doneInRun: StateFlow<Int>
        field = MutableStateFlow(0)

    /**
     * [chapter] was translated whole, whoever ran it: a failed or held entry for it goes, from the last [clear]'s Undo
     * too, and what a tap agreed to pay for one still queued is over. So for an entry queued as another row of its merged series
     * that is read from it. Told late, it settles only what is older than that run, and nothing once it stands no more.
     */
    suspend fun finished(chapter: ChapterKey) {
        val others = edit { all ->
            settleFinished(chapter, all)
            all.values + cleared.values
        }.filter { it.type == chapter.type && it.chapterId != chapter.chapterId }
        val run = wholeRun(chapter) ?: return
        if (others.isEmpty()) return
        // Outside the lock, as it reads the merged series and what is on the device
        val rows = subjects[chapter.type]
            ?.readFromCopy(chapter.chapterId, run.series.rawId, others.associate { it.chapterId to it.seriesId })
        if (rows.isNullOrEmpty()) return
        edit { all ->
            rows.map { ChapterKey(chapter.type, it) }.forEach { row ->
                finishedAs[row] = chapter to run
                settleFinished(row, all)
            }
        }
    }

    // Under [lock], as is the check it settles by, so a tap or a failure since the run that finished it is never lost
    private fun settleFinished(chapter: ChapterKey, all: MutableMap<ChapterKey, QueueEntry>) {
        fun settled(entry: QueueEntry) = when {
            isOver(entry, entry.state) -> null
            isFinishedSince(entry, entry.tap?.tappedAt) -> entry.untapped()
            else -> entry
        }
        all[chapter]?.let { entry ->
            val now = settled(entry)
            if (now != null) all[chapter] = now else all -= chapter
            if (now == null) newFailures -= chapter
        }
        cleared[chapter]?.let { entry ->
            val now = settled(entry)
            cleared = if (now != null) cleared + (chapter to now) else cleared - chapter
        }
    }

    // Under [lock]: whether [entry], left failed or held as [state] by its last run here, was finished since that began,
    // which leaves it nothing to retry or wait for
    private fun isOver(entry: QueueEntry, state: QueueState?) =
        (state is QueueState.Failed || state is QueueState.Held) && isFinishedSince(entry, beganAt[entry.key])

    // Whether a run that still stands translated [entry] whole after [moment], null for one before the process began.
    // A merged copy counts by the one run it was linked for: the two may be taken apart before its next; and never for
    // an entry asked for as its own copy
    private fun isFinishedSince(entry: QueueEntry, moment: Long?): Boolean {
        val asCopy = finishedAs[entry.key]?.takeUnless { entry.ownCopy }
            ?.let { (copy, run) -> run.takeIf { wholeRun(copy) == it } }
        return listOfNotNull(wholeRun(entry.key), asCopy).any { it.at > (moment ?: 0) }
    }

    /** How the last [run] ended for the user, however many chapters were already failed when it began; null for well. */
    suspend fun lastRunEnd(): RunEnd? = lock.withLock {
        val all = entries.value
        val full = newFailures.any { (all[it]?.state as? QueueState.Failed)?.code == ErrorCode.STORAGE_FAILED }
        when {
            pausedFlag.value && (runawayFlag.value || full) ->
                RunEnd.Paused(all.values.count { it.isQueued }, isFull = !runawayFlag.value)
            newFailures.isEmpty() -> null
            else -> RunEnd.Failed(newFailures.size, canRetry = !pausedFlag.value)
        }
    }

    /**
     * The saved queue, read and shown, for a screen that opens before anything has touched the queue; a job starts for
     * what it still holds to translate unless paused, and its run holds again whatever waits on something.
     */
    suspend fun restore() = change { }

    /**
     * A setting, a language model, the page models or what charges changed: the held chapters [replan] reaches are
     * planned again, but none held as off while translation still is.
     */
    suspend fun wake(replan: Replan) = change { all ->
        val off = !isOn()
        fun woken(entry: QueueEntry): QueueEntry {
            val state = entry.state as? QueueState.Held ?: return entry
            val wakes = replan.reaches(entry.series) && !(off && state.reason == HoldReason.OFF)
            return if (wakes) entry.copy(state = QueueState.Queued) else entry
        }
        all.replaceAll { _, entry -> woken(entry) }
        // Put back still held, one this reaches would wait for a wake that has been
        cleared = cleared.mapValues { woken(it.value) }
    }

    /**
     * Queues [chapters] of [series] (chapter id to source order), skipping any already queued. A [tap] marks each asked
     * for the engine it [agreed] to pay, null when nothing charged, and keeps an earlier agreement it does not replace.
     * Returns how many were added: new, failed before, or taken off while running. A tap fetches a language model
     * whose download failed again, as [retry] does. [ownCopy] is [QueueEntry.ownCopy], which a queued entry keeps once
     * it has it: whoever queues it again was shown that chapter too.
     */
    suspend fun enqueue(
        series: EntryId,
        chapters: List<Pair<Long, Long>>,
        tap: Boolean = false,
        agreed: Payees? = null,
        ownCopy: Boolean = false,
    ): Int = change { all ->
        val asked = agreed?.joined.takeIf { tap }
        if (tap) engines.retryModels()
        if (asked != null) forgetSpent(chapters.map { CachedChapter(series.storedType, series.rawId, it.first) })
        chapters.count { (chapterId, sourceOrder) ->
            val key = ChapterKey(series.storedType, chapterId)
            val held = all[key]
            if (held == null) {
                nextId++
                val entry = QueueEntry(nextId, series.rawId, chapterId, sourceOrder, series.storedType, asked)
                all[key] = entry.copy(ownCopy = ownCopy).tapped()
                return@count true
            }
            val now = when (val state = held.state) {
                is QueueState.Failed -> QueueState.Queued
                is QueueState.Running -> state.takenBack().takeIf { state.stopping }
                // A tap on a chapter held for want of one is the ask it waited for
                is QueueState.Held -> if (tap) QueueState.Queued else null
                QueueState.Queued -> null
            }
            val own = held.ownCopy || ownCopy
            all[key] = held.copy(asked = asked ?: held.asked, state = now ?: held.state, ownCopy = own)
                .let { if (asked == null) it else it.tapped() }
            now != null && held.state !is QueueState.Held
        }
    }

    suspend fun dequeue(chapters: Collection<ChapterKey>) = edit { all ->
        cleared = cleared - chapters.toSet()
        chapters.forEach { all.drop(it) }
    }

    suspend fun clear() = edit { all ->
        val taken = all.filterValues { !it.isStopping }
        // A second tap, with nothing left to take off, leaves the first one's Undo standing
        if (taken.isNotEmpty()) {
            clearedRunaway = pausedFlag.value && runawayFlag.value
            cleared = taken.mapValues { (_, entry) ->
                if (entry.state is QueueState.Running) entry.copy(state = QueueState.Queued) else entry
            }
        }
        all.keys.toList().forEach { all.drop(it) }
    }

    /**
     * Takes back what every tap so far agreed to pay, as Clear translations does: a chapter stays queued, and waits for
     * a new tap where its engine charges. One running stops at its next paid request.
     */
    suspend fun endTaps() = edit { all ->
        all.replaceAll { _, entry -> entry.untapped() }
        cleared = cleared.mapValues { it.value.untapped() }
    }

    /**
     * Puts back what the last [clear] took off, ahead of anything queued since, each as it was: its place, its failure
     * or hold, and what its tap agreed to pay. One still stopping carries on, and one queued again since stays as it is.
     * A queue an engine ran away on is paused for it again, as nobody resumed it.
     */
    suspend fun undoClear() = change { all ->
        val since = all.toMap()
        all.clear()
        cleared.forEach { (key, entry) ->
            val now = since[key]
            val state = now?.state
            all[key] = if (state is QueueState.Running) now.copy(state = state.takenBack()) else now ?: entry
        }
        since.forEach { (key, entry) -> if (key !in cleared) all[key] = entry }
        cleared = emptyMap()
        if (clearedRunaway) {
            clearedRunaway = false
            runawayFlag.value = true
            pausedFlag.value = true
        }
    }

    /**
     * Tries [chapters] again if they failed, every failed one when null, starting a job if none runs. A language model
     * whose download failed is fetched again, since a chapter that failed for it would otherwise fail at once.
     */
    suspend fun retry(chapters: Collection<ChapterKey>? = null) = change { all ->
        engines.retryModels()
        val again = all.filter { (key, entry) ->
            entry.state is QueueState.Failed && (chapters == null || key in chapters)
        }
        forgetSpent(again.values.filter { it.asked != null }.map { CachedChapter(it.type, it.seriesId, it.chapterId) })
        again.forEach { (key, entry) -> all[key] = entry.copy(state = QueueState.Queued).tapped() }
    }

    fun pause() {
        ending = null
        pausedFlag.value = true
    }

    // Every later chapter's tap would pay for as many answers again before stopping it too
    private fun ranAway(tap: Tap) {
        if (pausedFlag.value) return
        ending = tap
        runawayFlag.value = true
        pausedFlag.value = true
    }

    suspend fun resume() {
        endPause()
        change { }
    }

    private fun endPause() {
        cutOffs.clear()
        ending = null
        runawayFlag.value = false
        pausedFlag.value = false
    }

    /**
     * The end of a job that never reached [run], which lets the next change start one again. A [run] that ended has
     * settled all of this itself, and a change since may already have started the next.
     */
    suspend fun onRunStopped(atTimeLimit: Boolean, ran: Boolean) {
        if (ran) return
        if (atTimeLimit) pause()
        lock.withLock { jobDue = false }
    }

    /**
     * Translates chapters, up to [parallel] at once, until none is runnable (the queue empty, held or paused) and none
     * is running. A second call waits for the first to end, then takes what is left: WorkManager starts a job the
     * system stopped again at once, while the stopped one may still be ending a page. Stopped [atTimeLimit] it pauses
     * the queue, so it holds no service until asked; stopped for anything else it leaves the queue to that rerun.
     */
    suspend fun run(atTimeLimit: () -> Boolean = { false }) {
        var holdsRunner = false
        // Waiting included, so a run stopped at the time limit before its turn pauses the queue as one stopped in it does
        try {
            runner.lock()
            holdsRunner = true
            lock.withLock {
                newFailures.clear()
                doneInRun.value = 0
            }
            coroutineScope {
                while (true) {
                    // Decided under the lock a change takes, so an entry queued after the last is taken starts a job
                    val step = edit { all ->
                        val running = all.values.count { it.state is QueueState.Running }
                        val next = if (running < parallel().coerceAtLeast(1)) next(all) else null
                        val taken = next?.copy(state = QueueState.Running(++runs))
                        if (taken != null) all[taken.key] = taken
                        val over = next == null && running == 0
                        if (over) jobDue = false
                        Step(taken, over, all.toMap() to pausedFlag.value)
                    }
                    if (step.over) break
                    val entry = step.entry
                    if (entry == null) {
                        // Nothing to take: look again once any entry changes, or the queue is paused or resumed
                        combine(entries, pausedFlag, ::Pair).first { it != step.seen }
                        continue
                    }
                    launch {
                        try {
                            translate(entry)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Caught here, so one chapter's failure never cancels the others running beside it
                            logTranslationFailure(e) { "The background queue failed on chapter ${entry.chapterId}" }
                            settle(entry, QueueState.Failed.of(ErrorCode.UNKNOWN))
                        } finally {
                            // A run cancelled mid-chapter leaves it queued at its place, for the next job
                            withContext(NonCancellable) { settle(entry, QueueState.Queued) }
                        }
                    }
                }
            }
        } finally {
            // A run cancelled mid-chapter takes no more entries, so the next change starts a job again
            withContext(NonCancellable) { lock.withLock { jobDue = false } }
            // Before a run waiting for this one can take a chapter
            if (atTimeLimit()) pause()
            if (holdsRunner) runner.unlock()
        }
    }

    private class Step(val entry: QueueEntry?, val over: Boolean, val seen: Pair<Map<ChapterKey, QueueEntry>, Boolean>)

    private suspend fun translate(entry: QueueEntry) {
        var retried = false
        // An entry no tap agreed to pay for still runs on a free engine
        val free = Tap()
        while (true) {
            // Read before it is planned, so a change landing as it plans is checked once it runs
            val settings = settingsVersion(entry.series)
            var standing: Standing? = null
            val planned = taps.now()
            lock.withLock { beganAt[entry.key] = Tap.tick() }
            var roles = emptySet<EngineRole>()
            var tap = free
            val outcome = try {
                when (val plan = planOf(entry)) {
                    // Its chapter or series is gone, so it leaves uncounted
                    QueuePlan.Gone -> return settle(entry, null)
                    is QueuePlan.Held -> return settle(entry, QueueState.Held(plan.reason))
                    is QueuePlan.Skipped -> return settle(entry, skippedState(plan.status))
                    is QueuePlan.Run -> {
                        roles = plan.roles
                        val covered = TranslationPlanning.covers(current(entry)?.agreed, payees(roles))
                        // Nothing translates it now, or an engine it uses charges that no tap agreed to
                        if (plan.unready != null || !covered) {
                            val kept = plan.isFinished() && plan.run(keptCaller(entry)) == ChapterOutcome.Done
                            if (!kept && settingsVersion(entry.series) != settings) continue
                            val end = plan.unready.let {
                                if (it != null) skippedState(it) else QueueState.Held(HoldReason.CHARGES)
                            }
                            return settle(entry, end.takeUnless { kept }, kept)
                        }
                        tap = entries.value[entry.key]?.tap ?: free
                        // Paid for already with nowhere to keep it, by a reader showing the chapter
                        if (tap.unstored && payees(roles) != null) {
                            pause()
                            return settle(entry, QueueState.Failed.of(ErrorCode.STORAGE_FAILED))
                        }
                        // Pays only the engine a tap agreed to, read at each request, so one that starts charging
                        // mid-run is refused and the next plan holds the chapter; a tap made since its translation was
                        // deleted pays for the next plan alone
                        val agreed = Consent.Agreed(tap) {
                            current(entry)?.agreed.takeUnless {
                                tap.unstored || taps.isOverSince(entry.key, planned)
                            }
                        }
                        val stands = Standing(entry.series, plan, settings).also { standing = it }
                        val caller = TranslationCaller(agreed, { val _ = stands.check() }) {
                            !isPausedFor(tap) && isWanted(entry) && !stands.isOver
                        }
                        // One that failed as its engine was changed is planned under the new one instead
                        plan.run(caller).let {
                            if (it is ChapterOutcome.Failed && !stands.check()) ChapterOutcome.Stopped else it
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logTranslationFailure(e) { "Translating chapter ${entry.chapterId} in the background failed" }
                ChapterOutcome.Failed((e as? TranslationFailure)?.code ?: ErrorCode.UNKNOWN)
            }.let {
                // Planned again or left queued, a chapter nothing could store would be paid for twice under one tap, unless
                // its translation deleted or another tap ended that one
                val again = it == ChapterOutcome.SettingsChanged || it == ChapterOutcome.Stopped
                val stands = entries.value[entry.key]?.tap === tap
                if (again && stands && tap.unstored && payees(roles) != null) {
                    ChapterOutcome.Failed(ErrorCode.STORAGE_FAILED)
                } else {
                    it
                }
            }
            when (outcome) {
                ChapterOutcome.Done -> return settle(entry, null, translated = true)
                ChapterOutcome.Gone -> return settle(entry, null)
                ChapterOutcome.SettingsChanged -> continue
                is ChapterOutcome.Failed -> {
                    // Kept with why, unless it is worth one more try: a network fault on engines that do not charge
                    if (!retried && outcome.code?.mayPass == true && payees(roles) == null) {
                        retried = true
                        continue
                    }
                    // The next chapters would each be paid for with nowhere to keep them, one taken as this settles too
                    if (outcome.code == ErrorCode.STORAGE_FAILED && payees(roles) != null) pause()
                    return settle(entry, QueueState.Failed.of(outcome.code.takeUnless { outcome.partlyBlank }))
                }
                ChapterOutcome.Stopped -> {
                    if (pausedFlag.value) return settle(entry, QueueState.Queued)
                    if (standing?.isOver == true) continue
                    // Taken off meanwhile, it goes; queued again since, it waits its turn once more
                    return settle(entry, QueueState.Queued)
                }
            }
        }
    }

    /**
     * Whether a running chapter's [plan], made at settings version [seen], still stands: read again only where the version
     * moved, since most settings decide none of its answers, and before each request, so none goes out under an old key.
     */
    private inner class Standing(private val series: EntryId, private val plan: QueuePlan.Run, private var seen: Long) {
        private val checking = Mutex()

        @Volatile var isOver = false
            private set

        suspend fun check(): Boolean = checking.withLock {
            while (!isOver) {
                val now = settingsVersion(series)
                if (now == seen) break
                isOver = !isKept()
                seen = now
            }
            !isOver
        }

        // One that cannot be planned is over, so planning it in full says why
        private suspend fun isKept() = isOn() && try {
            plan.keyNow() == plan.key
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logTranslationFailure(e) { "A running chapter's plan could not be read again" }
            false
        }
    }

    // Held rather than dropped while translation is off, any type, so switching it back on resumes the queue
    private suspend fun planOf(entry: QueueEntry): QueuePlan {
        if (!isOn()) return QueuePlan.Held(HoldReason.OFF)
        return subjects[entry.type]?.plan(entry) ?: QueuePlan.Gone
    }

    private fun keptCaller(entry: QueueEntry) = TranslationCaller(Consent.KeptOnly) { isWanted(entry) }

    private fun isPausedFor(tap: Tap) = pausedFlag.value && tap !== ending

    private fun isWanted(entry: QueueEntry) = current(entry)?.state == entry.state

    // [entry] as it is now; null too once it is asked for as its own copy, which a run planned before may not be reading
    // and must not pay for
    private fun current(entry: QueueEntry) = entries.value[entry.key]?.takeIf { it.ownCopy == entry.ownCopy }

    // Ends a running chapter's turn in [end], or takes it off when null, counted done when it was [translated]; one
    // taken off meanwhile, or finished elsewhere ([isOver]), goes whatever its end, uncounted, and one its run already
    // settled is left as it is. One asked for as its own copy since is queued again, as this run may have read another
    private suspend fun settle(
        entry: QueueEntry,
        end: QueueState?,
        translated: Boolean = false,
    ) = edit { all ->
        val key = entry.key
        // Finished meanwhile by a reader, it has nothing left to list
        val held = all[key]
        val now = held?.state as? QueueState.Running ?: return@edit
        val state = if (held.ownCopy != entry.ownCopy) QueueState.Queued else end.takeUnless { isOver(held, it) }
        if (now.run != (entry.state as QueueState.Running).run) return@edit
        if (translated && !now.stopping) doneInRun.value++
        val undoable = cleared[key]
        cleared = when {
            undoable == null -> cleared
            state == null -> cleared - key
            else -> cleared + (key to undoable.copy(state = state))
        }
        when {
            state == null || now.stopping -> all -= key
            else -> {
                all[key] = all.getValue(key).copy(state = state)
                if (state is QueueState.Failed) newFailures += key
            }
        }
    }

    /** The series queued first, then reading order. */
    private fun next(all: Map<ChapterKey, QueueEntry>): QueueEntry? {
        if (pausedFlag.value) return null
        val runnable = all.values.filter { it.state == QueueState.Queued }
        val firstOfSeries = runnable.groupBy { it.series }.mapValues { (_, own) -> own.minOf { it.id } }
        return runnable.minWithOrNull(
            compareBy<QueueEntry> { firstOfSeries.getValue(it.series) }.thenBy { it.sourceOrder }.thenBy { it.id },
        )
    }

    // Taken off mid-run and then wanted again, it carries on rather than starting over
    private fun QueueState.Running.takenBack() = copy(stopping = false)

    // A running chapter is only marked, so its run stops at its next chunk and a queuing meanwhile can take it back
    private fun MutableMap<ChapterKey, QueueEntry>.drop(key: ChapterKey) {
        val entry = get(key) ?: return
        if (entry.state is QueueState.Running) {
            put(
                key,
                entry.copy(state = entry.state.copy(stopping = true)),
            )
        } else {
            remove(key)
        }
    }

    /** [edit], then a job started for what it left runnable when none is. */
    private suspend fun <T> change(block: suspend (MutableMap<ChapterKey, QueueEntry>) -> T): T {
        var start = false
        val result = edit { all ->
            block(all).also {
                // Not while translation is off, when a run would only hold every chapter again; switching it on wakes
                start = !jobDue && !pausedFlag.value && isOn() && all.values.any { it.state == QueueState.Queued }
                if (start) jobDue = true
            }
        }
        if (start) startJob()
        return result
    }

    private suspend fun <T> edit(block: suspend (MutableMap<ChapterKey, QueueEntry>) -> T): T = lock.withLock {
        load()
        val all = LinkedHashMap(entries.value)
        block(all).also {
            // An engine's runaway pauses the chapters left, so with none it is over; the user's own pause stands
            val isEmpty = loaded && all.values.none { !it.isStopping }
            if (isEmpty && pausedFlag.value && runawayFlag.value) endPause()
            val before = saved(entries.value.values)
            entries.value = all
            // The chapter in progress stays in the saved queue, so a run the system kills resumes it
            val now = saved(all.values)
            // Not before the saved queue was read, or the save would replace a file that could not be read yet
            if (now != before && loaded) saveSoon(now)
        }
    }

    // Under [lock]
    private fun saveSoon(now: List<QueueEntry>) {
        unsaved = now
        if (saver == null) saver = saveScope.launch { saveLatest() }
    }

    private suspend fun saveLatest() {
        var wait = SAVE_RETRY_FIRST
        while (lock.withLock { (unsaved != null).also { if (!it) saver = null } }) {
            if (saving.withLock { trySave() }) {
                wait = SAVE_RETRY_FIRST
            } else {
                delay(wait)
                wait = minOf(wait * 2, SAVE_RETRY_MOST)
            }
        }
    }

    // Under [saving]: one try at the queue as it is now, which stays unsaved until one lands
    private suspend fun trySave(): Boolean {
        val latest = lock.withLock { unsaved } ?: return true
        val saved = store.save(latest)
        lock.withLock {
            if (saved && unsaved === latest) unsaved = null
            notSaved.value = !saved
        }
        return saved
    }

    /**
     * Saves the queue now, for a verb about to delete what its taps paid for: a tap read back after the app is killed
     * would pay with no new one. Where it cannot be written (a full disk) the saved queue is dropped instead, so a
     * kill before a later save loses the list rather than charges. False when neither could be done.
     */
    suspend fun saveNow(): Boolean =
        saving.withLock { trySave() || store.save(emptyList()) } && lock.withLock { loaded }

    // A file that could not be read is read again at the next edit; the edits made meanwhile win over it and are saved
    // with it once it is read
    private suspend fun load() {
        if (loaded) return
        // Edits meanwhile wait unsaved, which the queue shows until the file is read and they are saved with it
        val read = store.load()
        if (read == null) {
            notSaved.value = true
            return
        }
        val meanwhile = entries.value
        entries.value = saved(read).map { it.tapped(onChapter = false) }.associateBy { it.key } + meanwhile
        nextId = maxOf(nextId, entries.value.values.maxOfOrNull { it.id } ?: 0L)
        loaded = true
        if (meanwhile.isNotEmpty()) {
            saveSoon(saved(entries.value.values))
        } else {
            notSaved.value = false
        }
    }

    // Under a tap of its own from now on, where it agreed to pay an engine. Spent by whoever runs the chapter, the queue
    // is saved without it
    private fun QueueEntry.tapped(onChapter: Boolean = true) = copy(
        tap = asked?.let {
            Tap(cutOffs, onChapter) {
                if (it ==
                    Tap.Ending.UNSTORED
                ) {
                    saveSpent()
                }
            }
        },
    )

    private fun QueueEntry.untapped() = copy(asked = null, tap = null)

    private fun saveSpent() {
        saveScope.launch { lock.withLock { if (loaded) saveSoon(saved(entries.value.values)) } }
    }

    private val QueueEntry.isQueued
        get() = state !is QueueState.Failed && !isStopping

    private val QueueEntry.isStopping get() = (state as? QueueState.Running)?.stopping == true

    // A chapter taken off while running is left out, so a process death before its run stops cannot bring it back. One
    // whose tap is spent waits for another once read back; a failed one runs only on Retry, a tap for what it agreed to
    private fun saved(entries: Collection<QueueEntry>) = entries.filter { !it.isStopping }.map {
        val failed = it.state is QueueState.Failed
        it.copy(
            asked = it.asked.takeIf { _ -> failed || it.tap?.unstored != true },
            state = if (failed) it.state else QueueState.Queued,
            tap = null,
        )
    }

    private companion object {
        val SAVE_RETRY_FIRST = 5.seconds
        val SAVE_RETRY_MOST = 5.minutes
    }
}

/**
 * Where a chapter its plan shows as [status] goes, both types' one rule, null to take it off: held while it waits on
 * an engine set up or a model on its way, failed where asking again cannot help.
 */
internal fun skippedState(status: TranslationStatus): QueueState? = when (status) {
    TranslationStatus.Off, TranslationStatus.AsWritten, TranslationStatus.NoText, is TranslationStatus.Translated,
    is TranslationStatus.Polished,
    -> null
    is TranslationStatus.Original -> when (status.reason) {
        // Picking an engine before typing its key must not end every queued chapter as done
        TranslationStatus.Reason.NO_ENGINE -> QueueState.Held(HoldReason.SETUP)
        TranslationStatus.Reason.DOWNLOADING,
        TranslationStatus.Reason.MODELS_MISSING,
        TranslationStatus.Reason.MODELS_FAILED,
        -> QueueState.Held(HoldReason.MODELS)
        TranslationStatus.Reason.LANGUAGE_MODEL_FAILED -> QueueState.Failed.of(ErrorCode.MODEL_DOWNLOAD_FAILED)
        TranslationStatus.Reason.UNSUPPORTED_LANGUAGE, TranslationStatus.Reason.UNREADABLE_LANGUAGE,
        -> QueueState.Failed.of(ErrorCode.LANGUAGE_NOT_SUPPORTED)
        TranslationStatus.Reason.ENGINE_FAILED -> QueueState.Failed.of(status.error ?: ErrorCode.UNKNOWN)
        TranslationStatus.Reason.INCOMPLETE -> QueueState.Failed.of(null)
        // A run's own ends, and the reader's own renderer rule, never a queue plan's; taken off, since queued again it
        // would plan the same and loop
        TranslationStatus.Reason.STOPPED, TranslationStatus.Reason.NOT_ASKED, TranslationStatus.Reason.CHECKING,
        TranslationStatus.Reason.CLASSIC_RENDERER, TranslationStatus.Reason.RENDERER_FAILED,
        -> null
    }
}
