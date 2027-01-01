// A removed local chapter's kept reading state (ChapterTombstone), carried on BackupManga and BackupNovel
// alike at 704, keyed by the chapter's url as its chapters and history are. Millis throughout; a null
// length, listened time or history duration is a row the chapter never had, a historyReadAt of 0 is
// history the user removed, as BackupHistory carries it.
package eu.kanade.tachiyomi.data.backup.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import mihon.core.common.extensions.toEpochMillisOrZero
import mihon.core.common.extensions.toInstantOrNull
import reikai.domain.backup.ReleaseDecision
import reikai.domain.backup.ReleaseLabel
import reikai.domain.backup.validHistoryDuration
import reikai.domain.chapter.ChapterTombstone
import reikai.domain.chapter.TombstoneSession
import reikai.domain.chapter.validCoverage
import kotlin.time.Instant

@Serializable
class BackupChapterTombstone(
    @ProtoNumber(1) var url: String,
    // 2 held the chapter number, never read back; an older backup's value is skipped. Do not reuse it.
    @ProtoNumber(3) var read: Boolean = false,
    @ProtoNumber(4) var bookmark: Boolean = false,
    @ProtoNumber(5) var progress: Long = 0,
    @ProtoNumber(6) var length: Long? = null,
    @ProtoNumber(7) var listenedMs: Long? = null,
    @ProtoNumber(8) var dateFetch: Long = 0,
    @ProtoNumber(9) var historyReadAt: Long = 0,
    @ProtoNumber(10) var historyDuration: Long? = null,
    @ProtoNumber(11) var sessions: List<BackupTombstoneSession> = emptyList(),
    @ProtoNumber(12) var removedAt: Long = 0,
    @ProtoNumber(13) var coverage: ReleaseDecision? = null,
    @ProtoNumber(14) var flags: List<ReleaseDecision> = emptyList(),
    @ProtoNumber(15) var releaseKey: String? = null,
    @ProtoNumber(16) var edits: List<ReleaseDecision> = emptyList(),
    @ProtoNumber(17) var label: ReleaseLabel? = null,
) {
    // From a file, so the progress is held to the type's own range, as a backed-up live chapter's is.
    fun toChapterTombstone(maxProgress: Long) = ChapterTombstone(
        url = url,
        releaseKey = releaseKey?.takeIf { it.isNotBlank() },
        read = read,
        bookmark = bookmark,
        progress = progress.coerceIn(0L, maxProgress),
        length = length,
        listenedMs = listenedMs,
        dateFetch = Instant.fromEpochMilliseconds(dateFetch),
        historyReadAt = historyReadAt.toInstantOrNull(),
        historyDuration = historyDuration?.let(::validHistoryDuration),
        sessions = sessions.map { TombstoneSession(it.endedAt, it.duration) },
        removedAt = removedAt,
        coverage = coverage?.takeIf { it.validCoverage() },
        flags = listOf("read" to read, "bookmark" to bookmark).mapNotNull { (field, state) ->
            flags.singleOrNull { it.field == field }?.takeIf {
                !it.cleared && it.origin.isNotBlank() && it.revision > 0 && it.value == (if (state) "1" else "0")
            }
        },
        label = label?.takeIf { it.sourceNumber.isFinite() },
        edits = listOf("number", "copy").mapNotNull { field ->
            edits.singleOrNull {
                it.field == field
            }?.takeIf { it.origin.isNotBlank() && it.revision > 0 && it.isEdit() }
        },
    )
}

private fun ReleaseDecision.isEdit() = when {
    cleared -> value == null
    field == "number" -> value?.toDoubleOrNull()?.isFinite() == true
    else -> value == null || value?.toLongOrNull() != null
}

@Serializable
class BackupTombstoneSession(
    @ProtoNumber(1) var endedAt: Long,
    @ProtoNumber(2) var duration: Long,
)

// Its history, sessions and listened time go in only with the History option, which carries a live chapter's.
fun ChapterTombstone.toBackup(withHistory: Boolean) = BackupChapterTombstone(
    url = url,
    read = read,
    bookmark = bookmark,
    progress = progress,
    length = length,
    listenedMs = listenedMs.takeIf { withHistory },
    dateFetch = dateFetch.toEpochMilliseconds(),
    historyReadAt = if (withHistory) historyReadAt.toEpochMillisOrZero() else 0,
    historyDuration = historyDuration.takeIf { withHistory },
    sessions = if (withHistory) sessions.map { BackupTombstoneSession(it.endedAt, it.duration) } else emptyList(),
    removedAt = removedAt,
    coverage = coverage,
    flags = flags,
    releaseKey = releaseKey,
    edits = edits,
    label = label,
)
