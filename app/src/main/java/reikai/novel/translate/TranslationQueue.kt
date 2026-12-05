// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/TranslationService.kt: the queue of
// chapters to pre-translate, its pause, and the queue saved across restarts (TranslationStore).
package reikai.novel.translate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import logcat.LogPriority
import reikai.novel.translate.ChapterTranslationResult.Original
import reikai.novel.translate.ChapterTranslationResult.Reason
import tachiyomi.core.common.util.system.logcat

/** A chapter waiting to be translated: the member it belongs to and its place in that member's reading order. */
@Serializable
data class TranslationTask(
    val id: Long,
    val novelId: Long,
    val chapterId: Long,
    val sourceOrder: Long,
    val priority: Int = 0,
)

/** Where the queue is kept across restarts. */
interface TranslationQueueStore {
    suspend fun load(): List<TranslationTask>

    suspend fun save(tasks: List<TranslationTask>)
}

/** What the runner does with a task under the settings now. */
sealed interface QueuePlan {
    class Translate(val spec: ChapterJobSpec) : QueuePlan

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
    private val translator: ChapterTranslator,
    private val specs: ChapterSpecs,
    private val store: TranslationQueueStore,
    private val pausedFlag: MutableStateFlow<Boolean>,
    /** Where the queue is saved from, behind the edits, so a burst of them writes the file once. */
    private val saveScope: CoroutineScope,
    /** Starts the foreground job, which calls [run]. */
    private val startJob: () -> Unit,
) {
    private val lock = Mutex()
    private val running = Mutex()
    private var loaded = false
    private var nextId = 0L
    private val tasks = mutableMapOf<Long, TranslationTask>()

    // Under [lock]: whether a job has been started and its run has not yet ended, so an enqueue needs no job of its own
    private var runDue = false

    // Under [lock]: chapters held for a language model, skipped until the next wake
    private val waiting = mutableSetOf<Long>()
    private var unsaved: List<TranslationTask>? = null
    private var saver: Job? = null

    val queued: StateFlow<List<TranslationTask>>
        field = MutableStateFlow(emptyList())

    val current: StateFlow<TranslationTask?>
        field = MutableStateFlow(null)

    val paused: StateFlow<Boolean> get() = pausedFlag

    /** The saved queue, read and shown, for a screen that opens before anything has touched the queue. */
    suspend fun restore() = edit { }

    /** A setting or a language model changed: held chapters are tried again, starting a job if none runs. */
    suspend fun wake() {
        val start = lock.withLock {
            load()
            waiting.clear()
            (tasks.isNotEmpty() && !pausedFlag.value && !runDue).also { if (it) runDue = true }
        }
        if (start) startJob()
    }

    /** Queues [chapters] of [novelId] (chapter id to source order), skipping any already queued. Returns how many. */
    suspend fun enqueue(novelId: Long, chapters: List<Pair<Long, Long>>, priority: Int = 0): Int {
        val (added, start) = edit {
            val added = chapters.count { (chapterId, sourceOrder) ->
                if (chapterId in tasks || current.value?.chapterId == chapterId) return@count false
                tasks[chapterId] = TranslationTask(++nextId, novelId, chapterId, sourceOrder, priority)
                true
            }
            (added > 0 && !pausedFlag.value && !runDue).also { if (it) runDue = true }.let { added to it }
        }
        if (start) startJob()
        return added
    }

    suspend fun dequeue(chapterIds: Collection<Long>) = edit { chapterIds.forEach { tasks -= it } }

    suspend fun clear() = edit { tasks.clear() }

    fun pause() {
        pausedFlag.value = true
    }

    suspend fun resume() {
        pausedFlag.value = false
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

    /** Translates tasks until none is runnable (the queue empty or paused); a second call while one runs returns. */
    suspend fun run() {
        if (!running.tryLock()) return
        try {
            while (true) {
                // Decided under the lock an enqueue takes, so a task added after the last is taken starts a job
                val task = edit { next()?.also { current.value = it }.also { runDue = it != null } } ?: return
                try {
                    translate(task)
                } finally {
                    withContext(NonCancellable) { edit { if (current.value == task) current.value = null } }
                }
            }
        } finally {
            // A run cancelled mid-chapter takes no more tasks, so the next enqueue starts a job again
            withContext(NonCancellable) { lock.withLock { runDue = false } }
            running.unlock()
        }
    }

    private suspend fun translate(task: TranslationTask) {
        while (true) {
            val settings = specs.settingsVersion(task)
            val result = try {
                val spec = when (val plan = specs.planFor(task)) {
                    is QueuePlan.Translate -> plan.spec
                    QueuePlan.Done -> break
                    QueuePlan.Wait -> {
                        lock.withLock { waiting += task.chapterId }
                        return
                    }
                }
                val caller = TranslationCaller(canTranslate = true) {
                    !pausedFlag.value && queued.value.any { it.chapterId == task.chapterId } &&
                        specs.settingsVersion(task) == settings
                }
                translator.translate(spec, caller)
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
        edit { tasks -= task.chapterId }
    }

    /** The highest priority, then the novel queued first, then reading order. */
    private fun next(): TranslationTask? {
        if (pausedFlag.value) return null
        val runnable = tasks.filterKeys { it !in waiting }
        val firstOfNovel = runnable.values.groupBy { it.novelId }.mapValues { (_, it) -> it.minOf { task -> task.id } }
        return runnable.values.minWithOrNull(
            compareByDescending<TranslationTask> { it.priority }
                .thenBy { firstOfNovel.getValue(it.novelId) }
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
        store.load().forEach { tasks[it.chapterId] = it }
        nextId = tasks.values.maxOfOrNull { it.id } ?: 0L
        loaded = true
    }
}
