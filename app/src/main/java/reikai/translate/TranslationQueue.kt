// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/TranslationService.kt: the queue of
// chapters to pre-translate, its pause, and the queue saved across restarts (TranslationStore).
package reikai.translate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.translate.ChapterTranslationResult.Original
import reikai.translate.ChapterTranslationResult.Reason
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.util.system.logcat

/** A chapter waiting to be translated: the series it belongs to and its place in that series' reading order. */
@Serializable
data class TranslationTask(
    val id: Long,
    // The file's field has always been named novelId, and a task with no type is a novel's, so every saved queue loads
    @SerialName("novelId") val seriesId: Long,
    val chapterId: Long,
    val sourceOrder: Long,
    val priority: Int = 0,
    val type: StoredType = StoredType.NOVELS,
    /** Queued by a tap, which an engine that charges per use translates; any other is held while one would charge. */
    val asked: Boolean = false,
    /** Why the chapter could not be translated; it stays listed, and is skipped until it is retried or queued again. */
    val failure: QueueFailure? = null,
) {
    val series: EntryId get() = EntryId.of(type, seriesId)
    val key: ChapterKey get() = ChapterKey(type, chapterId)
}

/** Why a queued chapter could not be translated. */
@Serializable
sealed interface QueueFailure {
    /** The engine failed. Saved by name, so a code a later version drops reads as unknown rather than losing the queue. */
    @Serializable
    @SerialName("engine")
    data class Engine(@SerialName("code") val name: String) : QueueFailure {
        constructor(code: ErrorCode) : this(code.name)

        val code: ErrorCode get() = ErrorCode.entries.firstOrNull { it.name == name } ?: ErrorCode.UNKNOWN
    }

    /** A manga chapter came back with some of its pages not translated. */
    @Serializable
    @SerialName("pages")
    data object PagesMissing : QueueFailure
}

/** How a manga chapter's pages ended in the queue. */
sealed interface PagesOutcome {
    data object Done : PagesOutcome

    data object Stopped : PagesOutcome

    /** Some pages were left unanswered, the first for [error] when the engine said. */
    data class Failed(val error: ErrorCode?) : PagesOutcome
}

/** Where the queue is kept across restarts. */
interface TranslationQueueStore {
    suspend fun load(): List<TranslationTask>

    suspend fun save(tasks: List<TranslationTask>)
}

/** What the runner does with a task under the settings now. */
sealed interface QueuePlan {
    /** A novel chapter, which [run] translates through its job. */
    class Translate(val run: suspend (TranslationCaller) -> ChapterTranslationResult) : QueuePlan

    /** A manga chapter's pages, which [run] translates. */
    class Pages(val run: suspend (TranslationCaller) -> PagesOutcome) : QueuePlan

    /** Nothing to translate: the novel is not translated, or the chapter is in the target language already. */
    data object Done : QueuePlan

    /** Not yet: its language model is still downloading; it is kept and tried again at the next [TranslationQueue.wake]. */
    data object Wait : QueuePlan
}

/** What the runner needs from the rest of the app: a task's job under the settings now, and those settings. */
interface ChapterSpecs {
    suspend fun planFor(task: TranslationTask): QueuePlan

    /** Counts every change to a setting that decides [task]'s answers; a running chapter compares it per chunk. */
    fun settingsVersion(task: TranslationTask): Long

    /** Whether translating [task] now would be charged for, which rules out trying it again unasked. */
    fun charges(task: TranslationTask): Boolean
}

/**
 * The background queue: chapters to translate ahead of reading, which only pre-translation on download fills and
 * nothing interactive waits on (an opened chapter joins its chapter's job directly). A task names only its chapter;
 * the runner joins that chapter's job under the settings current when it starts, and a setting changed mid-chapter
 * stops the old job at its next chunk and starts the new one. Enqueueing never unpauses and never starts a paused
 * queue; [run] is the foreground job's body and returns once no task is runnable and none is in progress.
 */
class TranslationQueue(
    private val specs: ChapterSpecs,
    private val store: TranslationQueueStore,
    private val pausedFlag: MutableStateFlow<Boolean>,
    /** Where the queue is saved from, behind the edits, so a burst of them writes the file once. */
    private val saveScope: CoroutineScope,
    /** How many chapters [run] translates at once, read each time it takes one. */
    private val parallel: () -> Int = { 1 },
    /** Starts the foreground job, which calls [run]. */
    private val startJob: () -> Unit,
) {
    private val lock = Mutex()
    private val runner = Mutex()
    private var loaded = false
    private var nextId = 0L
    private val tasks = mutableMapOf<ChapterKey, TranslationTask>()

    // Under [lock]: whether a job has been started and its run has not yet ended, so an enqueue needs no job of its own
    private var runDue = false

    // Under [lock]: chapters held for a language model, skipped until the next wake
    private val waiting = mutableSetOf<ChapterKey>()
    private var unsaved: List<TranslationTask>? = null
    private var saver: Job? = null

    /** The chapters still to translate, a failed one not among them. */
    val queued: StateFlow<List<TranslationTask>>
        field = MutableStateFlow(emptyList())

    /** The chapters that could not be translated, each kept until it is retried or removed. */
    val failed: StateFlow<List<TranslationTask>>
        field = MutableStateFlow(emptyList())

    // Bumped by a wake or a resume, which free a chapter without changing what is queued or running
    private val pokes = MutableStateFlow(0)

    /** The chapters being translated now; each stays in [queued] until it is done. */
    val running: StateFlow<Set<TranslationTask>>
        field = MutableStateFlow(emptySet())

    val paused: StateFlow<Boolean> get() = pausedFlag

    // Under [lock]: chapters that failed since the current run began, which its end tells the user about
    private var newFailures = 0

    /** How many chapters failed during the last [run], however many were already failed when it began. */
    suspend fun failedInLastRun(): Int = lock.withLock { newFailures }

    /** The saved queue, read and shown, for a screen that opens before anything has touched the queue. */
    suspend fun restore() = edit { }

    /** A setting or a language model changed: held chapters are tried again, starting a job if none runs. */
    suspend fun wake() {
        pokes.update { it + 1 }
        val start = lock.withLock {
            load()
            waiting.clear()
            (tasks.values.any { it.failure == null } && !pausedFlag.value && !runDue).also { if (it) runDue = true }
        }
        if (start) startJob()
    }

    /**
     * Queues [chapters] of [series] (chapter id to source order), skipping any already queued, which an [asked] queuing
     * marks asked. Returns how many were added.
     */
    suspend fun enqueue(
        series: EntryId,
        chapters: List<Pair<Long, Long>>,
        priority: Int = 0,
        asked: Boolean = false,
    ): Int {
        var freed = false
        val (added, start) = edit {
            val added = chapters.count { (chapterId, sourceOrder) ->
                val task = TranslationTask(
                    nextId + 1,
                    series.rawId,
                    chapterId,
                    sourceOrder,
                    priority,
                    series.storedType,
                    asked,
                )
                // A tap on a chapter held for want of one is the ask it waited for
                if (asked) {
                    tasks[task.key]?.let { held ->
                        tasks[task.key] = held.copy(asked = true)
                        if (waiting.remove(task.key)) freed = true
                    }
                }
                // Queued again, a failed chapter is tried again
                val failedBefore = tasks[task.key]?.takeIf { it.failure != null }
                if (failedBefore != null) {
                    tasks[task.key] = failedBefore.copy(failure = null)
                    return@count true
                }
                if (task.key in tasks) return@count false
                nextId++
                tasks[task.key] = task
                true
            }
            ((added > 0 || freed) && !pausedFlag.value && !runDue).also { if (it) runDue = true }.let { added to it }
        }
        if (freed) pokes.update { it + 1 }
        if (start) startJob()
        return added
    }

    suspend fun dequeue(chapters: Collection<ChapterKey>) = edit { chapters.forEach { tasks -= it } }

    suspend fun clear() = edit { tasks.clear() }

    /** Tries [chapters] again if they failed, every failed one when null, starting a job if none runs. */
    suspend fun retry(chapters: Collection<ChapterKey>? = null) {
        val start = edit {
            tasks.values.filter { it.failure != null && (chapters == null || it.key in chapters) }
                .forEach { tasks[it.key] = it.copy(failure = null) }
            (tasks.values.any { it.failure == null } && !pausedFlag.value && !runDue).also { if (it) runDue = true }
        }
        pokes.update { it + 1 }
        if (start) startJob()
    }

    fun pause() {
        pausedFlag.value = true
    }

    suspend fun resume() {
        pausedFlag.value = false
        pokes.update { it + 1 }
        if (lock.withLock {
                load()
                (tasks.values.any { it.failure == null } && !runDue).also { if (it) runDue = true }
            }
        ) {
            startJob()
        }
    }

    /**
     * The foreground job's end: one stopped at the time limit pauses the queue, so it holds no service until asked.
     * A job that never reached [run] lets the next enqueue start one again; a run that ended has done so itself, and
     * an enqueue since may already have started the next.
     */
    suspend fun onRunStopped(atTimeLimit: Boolean, ran: Boolean) {
        if (atTimeLimit) pause()
        if (!ran) lock.withLock { runDue = false }
    }

    /**
     * Translates tasks, up to [parallel] chapters at once, until none is runnable (the queue empty or paused) and none
     * is in progress; a second call while one runs returns.
     */
    suspend fun run() {
        if (!runner.tryLock()) return
        lock.withLock { newFailures = 0 }
        try {
            coroutineScope {
                while (true) {
                    // Only when every slot is taken, so a free one is used without giving way first
                    if (running.value.size >= parallel().coerceAtLeast(1)) {
                        combine(running, pokes) { now, _ -> now }.first { it.size < parallel().coerceAtLeast(1) }
                    }
                    // Decided under the lock an enqueue takes, so a task added after the last is taken starts a job
                    val step = edit {
                        val task = next()
                        if (task != null) running.update { it + task }
                        val over = task == null && running.value.isEmpty()
                        if (over) runDue = false
                        // As [queued] will show them, failed chapters out, so the wait below ends only on a change
                        val queuedNow = tasks.filterValues { it.failure == null }.keys.toSet()
                        Step(task, over, Seen(running.value, queuedNow, pokes.value))
                    }
                    if (step.over) break
                    val task = step.task
                    if (task == null) {
                        // A slot is free and nothing can take it: look again once a chapter ends or one is queued
                        combine(running, queued, pokes) { now, waiting, poked ->
                            Seen(now, waiting.mapTo(HashSet()) { it.key }, poked)
                        }.first { it != step.seen }
                        continue
                    }
                    launch {
                        try {
                            translate(task)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Caught here, so one chapter's failure never cancels the others running beside it
                            logcat(LogPriority.ERROR, e) { "The background queue failed on chapter ${task.chapterId}" }
                        } finally {
                            withContext(NonCancellable) { running.update { it - task } }
                        }
                    }
                }
            }
        } finally {
            // A run cancelled mid-chapter takes no more tasks, so the next enqueue starts a job again
            withContext(NonCancellable) { lock.withLock { runDue = false } }
            runner.unlock()
        }
    }

    private data class Seen(val running: Set<TranslationTask>, val queued: Set<ChapterKey>, val pokes: Int)

    private class Step(val task: TranslationTask?, val over: Boolean, val seen: Seen)

    private suspend fun translate(task: TranslationTask) {
        var retried = false

        // Kept with why, unless it is worth one more try: a network fault on an engine that does not charge
        suspend fun failedWith(failure: QueueFailure): Boolean {
            val again = !retried && failure is QueueFailure.Engine && failure.code in RETRIED && !specs.charges(task)
            if (again) {
                retried = true
            } else {
                edit {
                    tasks[task.key]?.let { tasks[task.key] = it.copy(failure = failure) }
                    newFailures++
                }
            }
            return again
        }
        while (true) {
            val settings = specs.settingsVersion(task)
            val caller = TranslationCaller(canTranslate = true) {
                !pausedFlag.value && queued.value.any { it.key == task.key } && specs.settingsVersion(task) == settings
            }
            val result = try {
                val translate = when (val plan = specs.planFor(task)) {
                    is QueuePlan.Translate -> plan.run
                    is QueuePlan.Pages -> when (val outcome = plan.run(caller)) {
                        PagesOutcome.Done -> break
                        is PagesOutcome.Failed -> {
                            val failure = outcome.error?.let { QueueFailure.Engine(it) } ?: QueueFailure.PagesMissing
                            if (failedWith(failure)) continue else return
                        }
                        // Stopped short: kept at its place for a resume, or planned again under changed settings
                        PagesOutcome.Stopped -> {
                            if (pausedFlag.value) return
                            if (specs.settingsVersion(task) != settings) continue
                            break
                        }
                    }
                    QueuePlan.Done -> break
                    QueuePlan.Wait -> {
                        lock.withLock { waiting += task.key }
                        return
                    }
                }
                translate(caller)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Translating chapter ${task.chapterId} in the background failed" }
                if (failedWith(QueueFailure.Engine((e as? TranslationFailure)?.code ?: ErrorCode.UNKNOWN))) continue
                return
            }
            if (result !is Original) break
            if (result.reason == Reason.ENGINE_FAILED || result.reason == Reason.INCOMPLETE) {
                // A chapter left partly unanswered failed the same way an unreadable answer does
                val code =
                    result.error ?: if (result.reason == Reason.INCOMPLETE) ErrorCode.BAD_ANSWER else ErrorCode.UNKNOWN
                if (failedWith(QueueFailure.Engine(code))) continue
                return
            }
            // Answered under settings changed meanwhile and not stored: planned again under the new ones
            if (result.reason == Reason.SETTINGS_CHANGED) continue
            if (result.reason != Reason.STOPPED) break
            // Still in the queue at its place, so a resume picks the chapter up again
            if (pausedFlag.value) return
            if (specs.settingsVersion(task) == settings) break
        }
        // Only its own task: one taken out and queued again meanwhile is a new task, translated after this ends
        edit { if (tasks[task.key]?.id == task.id) tasks -= task.key }
    }

    /** The highest priority, then the series queued first, then reading order. */
    private fun next(): TranslationTask? {
        if (pausedFlag.value) return null
        val runnable = tasks.filter { (key, task) ->
            task.failure == null && key !in waiting && running.value.none { it.key == key }
        }
        val firstOfSeries = runnable.values.groupBy { it.series }.mapValues { (_, it) -> it.minOf { task -> task.id } }
        return runnable.values.minWithOrNull(
            compareByDescending<TranslationTask> { it.priority }
                .thenBy { firstOfSeries.getValue(it.series) }
                .thenBy { it.sourceOrder }
                .thenBy { it.id },
        )
    }

    private suspend fun <T> edit(block: () -> T): T = lock.withLock {
        load()
        val before = tasks.values.toList()
        block().also {
            val now = tasks.values.sortedBy { it.id }
            queued.value = now.filter { it.failure == null }
            failed.value = now.filter { it.failure != null }
            // The chapter in progress stays in the saved queue, so a run the system kills resumes it
            if (now != before.sortedBy { it.id }) {
                unsaved = now
                if (saver == null) saver = saveScope.launch { saveLatest() }
            }
        }
    }

    private suspend fun saveLatest() {
        while (true) {
            val latest = lock.withLock {
                val next = unsaved
                unsaved = null
                if (next == null) saver = null
                next
            } ?: return
            store.save(latest)
        }
    }

    private suspend fun load() {
        if (loaded) return
        store.load().forEach { tasks[it.key] = it }
        nextId = tasks.values.maxOfOrNull { it.id } ?: 0L
        loaded = true
    }

    private companion object {
        // Faults that may pass on their own; any other would fail the same way again
        val RETRIED = setOf(ErrorCode.NETWORK_ERROR, ErrorCode.SERVICE_UNAVAILABLE)
    }
}
