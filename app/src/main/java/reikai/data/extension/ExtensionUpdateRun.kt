package reikai.data.extension

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.extension.model.InstallStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.data.task.AppTask
import reikai.data.task.AppTaskProgress
import reikai.domain.source.SourceKey
import reikai.novel.host.loggableUrl
import tachiyomi.core.common.util.system.logcat
import kotlin.time.Duration
import kotlin.time.TimeSource

/** One extension or plugin update a run installs. */
class ExtensionUpdateTask(
    /** The row's key, unique across both kinds. */
    val key: String,
    /** The sources its library use is counted over. */
    val sources: Set<SourceKey>,
    /** Installs it, reporting each step, and returns the step it ended on. */
    val install: suspend (onStep: (InstallStep) -> Unit) -> InstallStep,
    /** What cancelling it needs beyond its coroutine, such as an entry in the system installer's queue. */
    val cancel: () -> Unit = {},
)

/** How far a run has got. [remaining] is known once a few updates have finished. */
data class ExtensionUpdateProgress(val finished: Int, val failed: Int, val total: Int, val remaining: Duration?)

/**
 * Update all for both kinds, on the app scope so leaving the Extensions screen does not stop it. Updates
 * start most-used first, a few at a time, and one that fails leaves the rest to carry on.
 */
@Inject
@SingleIn(AppScope::class)
class ExtensionUpdateRun(
    @AppCoroutineScope private val scope: CoroutineScope,
    private val taskProgress: AppTaskProgress,
    private val librarySeries: LibrarySeriesCounts,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    /** Each update's step while the run lasts; a failed one keeps its error after the run ends. */
    val steps: StateFlow<Map<String, InstallStep>>
        field = MutableStateFlow<Map<String, InstallStep>>(emptyMap())

    /** Null while no run is going. */
    val progress: StateFlow<ExtensionUpdateProgress?>
        field = MutableStateFlow<ExtensionUpdateProgress?>(null)

    // Guards everything below and every write to the two flows, so a run ending and an update being added
    // never interleave.
    private val lock = Any()
    private val pending = mutableListOf<ExtensionUpdateTask>()
    private val unfinished = mutableMapOf<String, ExtensionUpdateTask>()
    private val active = mutableMapOf<String, Job>()
    private var running = false
    private var job: Job? = null
    private var runner: Job? = null

    // Wakes a run waiting for work: an update added or one finished.
    private val wakeups = Channel<Unit>(Channel.CONFLATED)

    /** Adds [tasks] to the run, starting one if none is going; an update already in the run is not added twice. */
    fun start(tasks: List<ExtensionUpdateTask>): Unit = synchronized(lock) {
        val fresh = tasks.distinctBy { it.key }.filter { it.key !in unfinished && (!running || it.key !in active) }
        if (fresh.isEmpty()) return
        pending += fresh
        fresh.forEach { unfinished[it.key] = it }
        steps.update { current -> current + fresh.associate { it.key to InstallStep.Pending } }
        progress.update {
            (it ?: ExtensionUpdateProgress(0, 0, 0, null)).let { p -> p.copy(total = p.total + fresh.size) }
        }
        report()
        wakeups.trySend(Unit)
        if (!running) {
            running = true
            // Wait for the last job that actually ran. A cancelled waiter can end while that job is still cleaning up.
            val previous = runner
            val next = scope.launch(start = CoroutineStart.LAZY) {
                previous?.join()
                val self = currentCoroutineContext()[Job]
                synchronized(lock) {
                    if (!running || job !== self) return@launch
                    runner = self
                }
                run()
            }
            job = next
            val _ = next.start()
        }
    }

    /** True when the run owns [key], including an active cancellation that is still finishing. */
    fun cancel(key: String): Boolean = synchronized(lock) {
        val task = unfinished.remove(key) ?: return@synchronized key in active
        pending.remove(task)
        steps.update { it - key }
        progress.update { it?.copy(total = it.total - 1, remaining = null) }
        report()
        active[key]?.cancel()
        wakeups.trySend(Unit)
        true
    }

    fun cancelAll() = synchronized(lock) {
        job?.cancel()
        running = false
        pending.clear()
        unfinished.clear()
        steps.value = emptyMap()
        progress.value = null
    }

    /** Keep the package reserved until the old installer queue has been cleared. */
    fun owns(key: String): Boolean = synchronized(lock) { key in unfinished || key in active }

    /** Clears [key]'s error from an earlier run, so a single install of it shows its own progress. */
    fun clearError(key: String) = synchronized(lock) {
        if (key !in unfinished) steps.update { it - key }
    }

    private suspend fun run() = taskProgress.during(AppTask.EXTENSION_UPDATE) {
        val self = currentCoroutineContext()[Job]
        try {
            runQueue(self)
        } finally {
            // Still marked running only if this run failed: an ordinary end and Cancel all clear it, and a newer
            // run holds a different job. A failed run must not leave every later Update all queued behind it.
            synchronized(lock) {
                if (running && job === self) {
                    pending.clear()
                    unfinished.clear()
                    end()
                }
            }
        }
    }

    private suspend fun runQueue(self: Job?) {
        synchronized(lock) { report() }
        val uses = try {
            librarySeries.bySource()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Library counts unavailable; updating in list order" }
            emptyMap()
        }
        val started = timeSource.markNow()
        val slots = Semaphore(MAX_AT_ONCE)
        coroutineScope {
            while (true) {
                slots.acquire()
                // Picked when a slot frees, so an update added mid-run still goes by its use.
                // A cancelled run reaches here when nothing it ran suspended, and must not take a newer run's update:
                // its launch would never run, leaving the update marked unfinished for good.
                val next = synchronized(lock) {
                    if (job !== self) return@synchronized null
                    val task = pending.maxByOrNull { it.sources.sumOf { source -> uses[source] ?: 0L } }
                        ?: return@synchronized null
                    pending.remove(task)
                    launch(start = CoroutineStart.LAZY) {
                        finish(task, install(task), started.elapsedNow())
                    }.also { child ->
                        active[task.key] = child
                        // A child cancelled before launch still owes its slot back.
                        child.invokeOnCompletion {
                            synchronized(lock) {
                                if (active[task.key] === child) active.remove(task.key)
                            }
                            slots.release()
                            wakeups.trySend(Unit)
                        }
                    }
                }
                if (next != null) {
                    val _ = next.start()
                    continue
                }
                slots.release()
                // Nothing left to start: the run ends once nothing is in flight either, and otherwise waits for an
                // update to be added or one to finish. Decided under the lock, so start() sees the end it causes.
                val ended = synchronized(lock) {
                    job !== self || (pending.isEmpty() && active.isEmpty()).also { if (it) end() }
                }
                if (ended) break
                wakeups.receive()
            }
        }
    }

    // Under the lock. A failed update's error stays on its row once the run is over.
    private fun end() {
        running = false
        steps.update { current -> current.filterValues { it is InstallStep.Error } }
        progress.value = null
    }

    // By instance, so an install left over from a cancelled run never reports into the same extension re-added since.
    private suspend fun install(task: ExtensionUpdateTask): InstallStep = try {
        task.install { step ->
            synchronized(lock) {
                if (unfinished[task.key] ===
                    task
                ) {
                    steps.update { it + (task.key to step) }
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        // Throwable, as a single plugin install catches: an Error from the plugin host is one update failing.
        // A plugin's key is its URL, whose query can carry a token.
        logcat(LogPriority.ERROR, e) { "Extension update failed: ${loggableUrl(task.key)}" }
        InstallStep.Error.from(e)
    } finally {
        // Once the collector stops, it can no longer enqueue an install after this cleanup.
        if (!currentCoroutineContext().isActive) {
            runCatching { task.cancel() }.onFailure {
                logcat(LogPriority.WARN, it) { "Extension update cancellation failed: ${loggableUrl(task.key)}" }
            }
        }
    }

    private fun finish(task: ExtensionUpdateTask, end: InstallStep, elapsed: Duration) = synchronized(lock) {
        if (unfinished[task.key] !== task) return@synchronized
        unfinished.remove(task.key)
        val key = task.key
        steps.update { if (end is InstallStep.Error) it + (key to end) else it - key }
        progress.update { current ->
            current ?: return@update null
            val finished = current.finished + 1
            current.copy(
                finished = finished,
                failed = current.failed + if (end is InstallStep.Error) 1 else 0,
                remaining = if (finished >= ESTIMATE_AFTER) elapsed / finished * (current.total - finished) else null,
            )
        }
        report()
    }

    // Under the lock, so the banner's count matches what progress just became.
    private fun report() {
        progress.value?.let { taskProgress.report(AppTask.EXTENSION_UPDATE, it.finished, it.total) }
    }

    companion object {
        /** Downloads at once: enough to keep the installer fed, few enough that most-used-first holds. */
        const val MAX_AT_ONCE = 3

        /** Finished updates before the time left is estimated from their average. */
        const val ESTIMATE_AFTER = 3
    }
}

/** How many library series each source holds, manga and novels, which orders an update run. */
fun interface LibrarySeriesCounts {
    suspend fun bySource(): Map<SourceKey, Long>
}
