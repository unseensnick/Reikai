// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), app/.../translation/TranslationService.kt: the queue of
// chapters to pre-translate, its pause, and the queue saved across restarts (TranslationStore).
package reikai.novel.translate

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** What the runner needs from the rest of the app: a task's job under the settings now, and those settings. */
interface ChapterSpecs {
    /** The job [task] joins under the settings now, or null when the chapter has nothing to translate. */
    suspend fun specFor(task: TranslationTask): ChapterJobSpec?

    /** The global settings a running chapter is checked against before each chunk. */
    fun settingsNow(): String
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
    /** Starts the foreground job, which calls [run]. */
    private val startJob: () -> Unit,
) {
    private val lock = Mutex()
    private val running = Mutex()
    private var loaded = false
    private var nextId = 0L
    private val tasks = mutableMapOf<Long, TranslationTask>()

    val queued: StateFlow<List<TranslationTask>>
        field = MutableStateFlow(emptyList())

    val current: StateFlow<TranslationTask?>
        field = MutableStateFlow(null)

    val paused: StateFlow<Boolean> get() = pausedFlag

    /** Queues [chapters] of [novelId] (chapter id to source order), skipping any already queued. Returns how many. */
    suspend fun enqueue(novelId: Long, chapters: List<Pair<Long, Long>>, priority: Int = 0): Int {
        val added = edit {
            chapters.count { (chapterId, sourceOrder) ->
                if (chapterId in tasks || current.value?.chapterId == chapterId) return@count false
                tasks[chapterId] = TranslationTask(++nextId, novelId, chapterId, sourceOrder, priority)
                true
            }
        }
        if (added > 0 && !pausedFlag.value) startJob()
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
                tasks.isNotEmpty()
            }
        ) {
            startJob()
        }
    }

    /** The foreground job's end: one stopped at the time limit pauses the queue, so it holds no service until asked. */
    fun onRunStopped(atTimeLimit: Boolean) {
        if (atTimeLimit) pause()
    }

    /** Translates tasks until none is runnable (the queue empty or paused); a second call while one runs returns. */
    suspend fun run() {
        if (!running.tryLock()) return
        try {
            while (!pausedFlag.value) {
                val task = edit { next()?.also { current.value = it } } ?: return
                try {
                    translate(task)
                } finally {
                    edit { if (current.value == task) current.value = null }
                }
            }
        } finally {
            running.unlock()
        }
    }

    private suspend fun translate(task: TranslationTask) {
        while (true) {
            val settings = specs.settingsNow()
            val result = try {
                val spec = specs.specFor(task) ?: break
                val caller = TranslationCaller(canTranslate = true) {
                    !pausedFlag.value && queued.value.any { it.chapterId == task.chapterId } &&
                        specs.settingsNow() == settings
                }
                translator.translate(spec, caller)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed chapter is not queued again; it is tried again when it is next downloaded, opened or queued
                logcat(LogPriority.ERROR, e) { "Translating chapter ${task.chapterId} in the background failed" }
                break
            }
            if (result !is Original || result.reason != Reason.STOPPED) break
            // Still in the queue at its place, so a resume picks the chapter up again
            if (pausedFlag.value) return
            if (specs.settingsNow() == settings) break
        }
        edit { tasks -= task.chapterId }
    }

    /** The highest priority, then the novel queued first, then reading order. */
    private fun next(): TranslationTask? {
        val firstOfNovel = tasks.values.groupBy { it.novelId }.mapValues { (_, it) -> it.minOf { task -> task.id } }
        return tasks.values.minWithOrNull(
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
            if (now != before.sortedBy { it.id }) store.save(now)
        }
    }

    private suspend fun load() {
        if (loaded) return
        store.load().forEach { tasks[it.chapterId] = it }
        nextId = tasks.values.maxOfOrNull { it.id } ?: 0L
        loaded = true
    }
}
