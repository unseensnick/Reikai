package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupChapterTombstone
import eu.kanade.tachiyomi.data.backup.models.toBackup
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.library.StoredType
import kotlin.reflect.KMutableProperty1

/**
 * A chunk's removed chapters' kept states, both content types, which ride under Chapters and hold their history
 * when the backup has both. By their own rows, since a local series whose every chapter is gone has no chapter rows.
 */
class ChapterTombstoneBackupParts<E, B>(
    private val type: StoredType,
    private val tombstones: ChapterTombstoneRepository,
    private val id: (E) -> Long,
    private val field: KMutableProperty1<B, List<BackupChapterTombstone>>,
) {
    suspend fun chapters(batch: List<Pair<E, B>>, withHistory: Boolean) =
        batch.writeRows(tombstones.getByOwners(type, batch.map { id(it.first) }), id) { _, backup, kept ->
            field.set(backup, kept.map { it.toBackup(withHistory) })
        }
}
