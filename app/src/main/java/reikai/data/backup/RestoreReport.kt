package reikai.data.backup

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING

/** What the last restore did, section by section, kept after the app closes so it can be read again. */
@Serializable
data class RestoreReport(
    val status: Status,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val sections: List<RestoreSectionOutcome> = emptyList(),
    /** The first [MAX_LISTED_FAILURES]; [failureCount] counts them all. */
    val failures: List<RestoreFailure> = emptyList(),
    val failureCount: Int = 0,
    /** What stopped a FAILED run. */
    val error: String? = null,
) {
    /** RUNNING is also what a run the process lost leaves behind; [RestoreReportStore] reads that as interrupted. */
    enum class Status { RUNNING, FINISHED, CANCELLED, FAILED }
}

enum class RestoreSection {
    CATEGORIES,
    MANGA,
    NOVELS,
    APP_SETTINGS,
    SOURCE_SETTINGS,
    SAVED_SEARCHES,
    READER_FONTS,
    EXTENSION_REPOS,
    EXTENSIONS,
}

@Serializable
data class RestoreSectionOutcome(
    val section: RestoreSection,
    val done: Boolean = false,
    /** Library sections only: the series it restored. */
    val restored: Int = 0,
    val failed: Int = 0,
    /** Library sections only: the table's highest row id before and after the entries restored. */
    val idsBefore: Long? = null,
    val idsAfter: Long? = null,
) {
    /** The row ids this section inserted: a new row took the next id, and an existing series is updated in place. */
    val addedIds: LongRange
        get() = if (idsBefore != null && idsAfter != null) idsBefore + 1..idsAfter else LongRange.EMPTY
}

/** One failure, worded as the error log words it. */
@Serializable
data class RestoreFailure(val section: RestoreSection, val message: String, val at: Long)

const val MAX_LISTED_FAILURES = 500

/**
 * A failure's text and a run's error are cut to this, since an error message can carry a whole page and the
 * report is shared whole.
 */
const val MAX_FAILURE_LENGTH = 300

/** Cut to [MAX_FAILURE_LENGTH], one short rather than splitting a surrogate pair into a lone half. */
private fun String.cutForReport(): String = when {
    length <= MAX_FAILURE_LENGTH -> this
    this[MAX_FAILURE_LENGTH - 1].isHighSurrogate() -> take(MAX_FAILURE_LENGTH - 1)
    else -> take(MAX_FAILURE_LENGTH)
}

/**
 * The last restore's report: held in memory for the screen while a run updates it, and written to a file at each
 * batch and section, so a run the process loses still leaves its report, and a run WorkManager starts again
 * overwrites it from the beginning.
 */
@Inject
@SingleIn(AppScope::class)
class RestoreReportStore(context: Context) {

    private val file = File(context.noBackupFilesDir, "restore-report.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val writing = Mutex()

    val report: StateFlow<RestoreReport?>
        field = MutableStateFlow<RestoreReport?>(null)

    /** Reads the saved report once, unless a run in this process already holds a newer one. */
    suspend fun load() {
        if (report.value != null) return
        val saved = withIOContext {
            runCatching { json.decodeFromString<RestoreReport>(file.readText()) }.getOrNull()
        }
        report.compareAndSet(null, saved)
    }

    suspend fun begin(sections: List<RestoreSection>, now: Long = System.currentTimeMillis()) {
        report.value = RestoreReport(
            status = RestoreReport.Status.RUNNING,
            startedAt = now,
            sections = sections.map { RestoreSectionOutcome(it) },
        )
        save()
    }

    fun fail(section: RestoreSection, message: String, now: Long = System.currentTimeMillis()) = edit { report ->
        report.copy(
            failures = if (report.failures.size < MAX_LISTED_FAILURES) {
                report.failures + RestoreFailure(section, message.cutForReport(), now)
            } else {
                report.failures
            },
            failureCount = report.failureCount + 1,
        ).withSection(section) { it.copy(failed = it.failed + 1) }
    }

    fun restored(section: RestoreSection, count: Int) = edit { report ->
        report.withSection(section) { it.copy(restored = it.restored + count) }
    }

    fun added(section: RestoreSection, idsBefore: Long, idsAfter: Long) = edit { report ->
        report.withSection(section) { it.copy(idsBefore = idsBefore, idsAfter = idsAfter) }
    }

    suspend fun done(section: RestoreSection) {
        edit { report -> report.withSection(section) { it.copy(done = true) } }
        save()
    }

    /** Non-cancellable, since a cancelled run is finished from its worker's finally. */
    suspend fun finish(status: RestoreReport.Status, error: String? = null, now: Long = System.currentTimeMillis()) =
        withContext(NonCancellable) {
            edit { it.copy(status = status, finishedAt = now, error = error?.cutForReport()) }
            save()
        }

    suspend fun save() {
        withIOContext {
            writing.withLock {
                // Read under the lock: sections save side by side, and the last to write must write the newest.
                val current = report.value ?: return@withLock
                try {
                    val part = File(file.parentFile, "${file.name}.part")
                    part.writeText(json.encodeToString(RestoreReport.serializer(), current))
                    // Replaces the old report in one step, so a failed or interrupted save keeps the last one.
                    Files.move(part.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                } catch (e: Exception) {
                    // The report is a record of the run; failing to write it must not fail the restore.
                    logcat(LogPriority.ERROR, e) { "Could not save the restore report" }
                }
            }
        }
    }

    private fun edit(change: (RestoreReport) -> RestoreReport) = report.update { it?.let(change) }

    private fun RestoreReport.withSection(
        section: RestoreSection,
        change: (RestoreSectionOutcome) -> RestoreSectionOutcome,
    ) = copy(sections = sections.map { if (it.section == section) change(it) else it })
}
