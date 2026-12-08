// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/TranslationService.kt: the queue of
// chapters to pre-translate, its pause, and the queue saved across restarts (TranslationStore).
package reikai.novel.translate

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
import reikai.novel.translate.ChapterTranslationResult.Original
import reikai.novel.translate.ChapterTranslationResult.Reason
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
) {
    val series: EntryId get() = EntryId.of(type, seriesId)
    val key: ChapterKey get() = ChapterKey(type, chapterId)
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

    /** A manga chapter's pages, which [run] translates; true once every page is done, false when it stopped short. */
    class Pages(val run: suspend (TranslationCaller) -> Boolean) : QueuePlan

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

    val queued: StateFlow<List<TranslationTask>>
        field = MutableStateFlow(emptyList())

    // Bumped by a wake or a resume, which free a chapter without changing what is queued or running
    private val pokes = MutableStateFlow(0)

    /** The chapters being translated now; each stays in [queued] until it is done. */
    val running: StateFlow<Set<TranslationTask>>
        field = MutableStateFlow(emptySet())

    val paused: StateFlow<Boolean> get() = pausedFlag

    /** The saved queue, read and shown, for a screen that opens before anything has touched the queue. */
    suspend fun restore() = edit { }

    /** A setting or a language model changed: held chapters are tried again, starting a job if none runs. */
    suspend fun wake() {
        pokes.update { it + 1 }
        val start = lock.withLock {
            load()
            waiting.clear()
            (tasks.isNotEmpty() && !pausedFlag.value && !runDue).also { if (it) runDue = true }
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
                if (asked) tasks[task.key]?.let { tasks[task.key] = it.copy(asked = true) }
                if (task.key in tasks || running.value.any { it.key == task.key }) return@count false
                nextId++
                tasks[task.key] = task
                true
            }
            (added > 0 && !pausedFlag.value && !runDue).also { if (it) runDue = true }.let { added to it }
        }
        if (start) startJob()
        return added
    }

    suspend fun dequeue(chapters: Collection<ChapterKey>) = edit { chapters.forEach { tasks -= it } }

    suspend fun clear() = edit { tasks.clear() }

    fun pause() {
        pausedFlag.value = true
    }

    suspend fun resume() {
        pausedFlag.value = false
        pokes.update { it + 1 }
        if (lock.withLock {
                load()
                (tasks.isNotEmpty() && !runDue).also { if (it) runDue = true }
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
                        Step(task, over, Seen(running.value, tasks.keys.toSet(), pokes.value))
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
        while (true) {
            val settings = specs.settingsVersion(task)
            val caller = TranslationCaller(canTranslate = true) {
                !pausedFlag.value && queued.value.any { it.key == task.key } && specs.settingsVersion(task) == settings
            }
            val result = try {
                val translate = when (val plan = specs.planFor(task)) {
                    is QueuePlan.Translate -> plan.run
                    is QueuePlan.Pages -> {
                        if (plan.run(caller)) break
                        // Stopped short: kept at its place for a resume, or planned again under changed settings
                        if (pausedFlag.value) return
                        if (specs.settingsVersion(task) != settings) continue
                        break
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
                // A failed chapter is not queued again; it is tried again when it is next downloaded, opened or queued
                logcat(LogPriority.ERROR, e) { "Translating chapter ${task.chapterId} in the background failed" }
                break
            }
            if (result !is Original) break
            // Answered under settings changed meanwhile and not stored: planned again under the new ones
            if (result.reason == Reason.SETTINGS_CHANGED) continue
            if (result.reason != Reason.STOPPED) break
            // Still in the queue at its place, so a resume picks the chapter up again
            if (pausedFlag.value) return
            if (specs.settingsVersion(task) == settings) break
        }
        edit { tasks -= task.key }
    }

    /** The highest priority, then the series queued first, then reading order. */
    private fun next(): TranslationTask? {
        if (pausedFlag.value) return null
        val runnable = tasks.filterKeys { key -> key !in waiting && running.value.none { it.key == key } }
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
            queued.value = now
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
}
