package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupChapterTombstone
import eu.kanade.tachiyomi.data.backup.models.BackupReadingSession
import eu.kanade.tachiyomi.data.backup.models.BackupReleaseChapter
import eu.kanade.tachiyomi.data.backup.models.BackupReleaseFields
import reikai.domain.backup.ReleaseActivity
import reikai.domain.backup.ReleaseInfo
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.library.StoredType
import kotlin.reflect.KMutableProperty1

/** Both formats read the same chapter snapshot and apply the same history gate to kept local files. */
internal class ChapterBackupParts<E, H, B : BackupReleaseFields<*, H>>(
    private val type: StoredType,
    private val id: (E) -> Long,
    private val releases: ReleaseBackupStore,
    tombstones: ChapterTombstoneRepository,
    field: KMutableProperty1<B, List<BackupChapterTombstone>>,
    private val encode: (ReleaseActivity, Long, Long) -> H,
) {
    private val keptStates = ChapterTombstoneBackupParts(type, tombstones, id, field)

    suspend fun chapters(
        batch: List<Pair<E, B>>,
        withHistory: Boolean,
        write: suspend (List<Long>, Map<Long, Map<Long, ReleaseInfo>>, Set<Long>) -> Unit,
    ) {
        val owners = batch.map { id(it.first) }
        releases.snapshot(type, owners, withHistory) { byOwner, activity ->
            val retained = byOwner.filterValues { rows -> rows.values.any { it.unavailableAt != null } }
            write(owners, byOwner, releases.placeholders(type, retained.keys.toList()))
            keptStates.chapters(batch, withHistory)
            if (withHistory) history(batch, activity)
        }
    }

    suspend fun history(
        batch: List<Pair<E, B>>,
        activity: Map<Long, List<ReleaseActivity>>? = null,
    ) {
        val rows = activity ?: releases.activity(type, batch.map { id(it.first) })
        batch.writeRows(rows, id) { _, backup, logs -> backup.writeReleaseActivity(logs, encode) }
        keptStates.history(batch)
    }
}

/** The two reads share a snapshot. A missing key must fail the backup, never fall back to a reused URL. */
internal inline fun <T, C : BackupReleaseChapter> BackupReleaseFields<C, *>.writeReleases(
    rows: List<T>,
    releases: Map<Long, ReleaseInfo>,
    id: (T) -> Long,
    placeholders: Set<Long> = emptySet(),
    encode: (T) -> C,
) {
    val legacy = ArrayList<C>(rows.size)
    val separate = mutableListOf<C>()
    for (row in rows) {
        if (id(row) in placeholders) continue
        val info = releases.getValue(id(row))
        val chapter = encode(row)
        chapter.release = info
        chapter.volume = info.volume
        chapter.number = info.number
        chapter.language = info.language
        chapter.sourceChapterNumber = info.sourceNumber
        chapter.copyMark = info.copyMark
        if (info.unsafe) separate.add(chapter) else legacy.add(chapter)
    }
    chapters = legacy
    separateChapters = separate
}

/** A session can survive without a history row. Only a history row can carry an explicit reset. */
internal inline fun <H> BackupReleaseFields<*, H>.writeReleaseActivity(
    activity: List<ReleaseActivity>,
    encode: (ReleaseActivity, Long, Long) -> H,
) {
    releaseActivity = activity
    val legacyHistory = mutableListOf<H>()
    val sessions = mutableListOf<BackupReadingSession>()
    for (row in activity) {
        if (row.unsafe) continue
        row.duration?.let { legacyHistory.add(encode(row, row.readAt ?: 0, it)) }
        row.sessions.mapTo(sessions) { BackupReadingSession(row.url, it.endedAt, it.duration) }
    }
    history = legacyHistory
    readingSessions = sessions
}
