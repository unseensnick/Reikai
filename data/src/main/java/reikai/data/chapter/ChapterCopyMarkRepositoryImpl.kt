package reikai.data.chapter

import app.cash.sqldelight.Query
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import mihon.core.metro.AppCoroutineScope
import reikai.data.HeldRows
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterCoverage
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.CopyMarkReport
import reikai.domain.chapter.CoverageEdit
import reikai.domain.chapter.chapterCoverage
import reikai.domain.chapter.copyMarkOf
import reikai.domain.chapter.loadedMarks
import reikai.domain.chapter.toStoredValue
import reikai.domain.library.StoredType
import tachiyomi.data.Database

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ChapterCopyMarkRepositoryImpl(
    private val database: Database,
    @AppCoroutineScope scope: CoroutineScope,
) : ChapterCopyMarkRepository {

    private val queries = database.chapter_copy_markQueries

    // Held so a reader can read the marks on a page turn without suspending.
    private val manga = HeldRows(marksOf(queries.getMangaMarks(::row)), scope, emptyMap())
    private val novels = HeldRows(marksOf(queries.getNovelMarks(::row)), scope, emptyMap())

    private fun marksOf(query: Query<ChapterCopyMark>) = query.asFlow().map { byOwner(it.awaitAsList()) }

    private fun of(type: StoredType) = if (type == StoredType.NOVELS) novels else manga

    override fun marks(type: StoredType): StateFlow<Map<Long, Map<String, CopyMark>>> = of(type).held

    override suspend fun loadedMarks(type: StoredType) = of(type).loaded()

    override suspend fun loadedMarks(type: StoredType, ownerId: Long): Map<String, CopyMark> =
        when (type) {
            StoredType.NOVELS -> queries.getNovelMarksOf(ownerId, ::row)
            StoredType.MANGA -> queries.getMangaMarksOf(ownerId, ::row)
        }.awaitAsList().associate { it.url to it.mark }

    override suspend fun set(type: StoredType, marks: List<ChapterCopyMark>) {
        database.transaction {
            database.release_referenceQueries.ensureWriter()
            marks.forEach {
                val group = groupOf(it.mark)
                database.recordReleaseEdit(type, it.ownerId, it.url, "copy", group?.toString(), cleared = false)
                when (type) {
                    StoredType.NOVELS -> queries.upsertNovel(it.ownerId, it.url, group)
                    StoredType.MANGA -> queries.upsertManga(it.ownerId, it.url, group)
                }
            }
        }
    }

    override suspend fun restore(type: StoredType, marks: List<ChapterCopyMark>) {
        database.transaction {
            marks.forEach {
                val group = groupOf(it.mark)
                when (type) {
                    StoredType.NOVELS -> queries.restoreNovel(it.ownerId, it.url, group)
                    StoredType.MANGA -> queries.restoreManga(it.ownerId, it.url, group)
                }
            }
        }
    }

    override suspend fun clear(type: StoredType, ownerId: Long, urls: List<String>) {
        database.transaction {
            database.release_referenceQueries.ensureWriter()
            urls.forEach {
                database.recordReleaseEdit(type, ownerId, it, "copy", null, cleared = true)
                when (type) {
                    StoredType.NOVELS -> queries.deleteNovel(ownerId, it)
                    StoredType.MANGA -> queries.deleteManga(ownerId, it)
                }
            }
        }
    }

    override suspend fun coverage(type: StoredType, ownerId: Long, chapterId: Long, url: String): CoverageEdit? =
        database.transactionWithResult {
            // Give the editor a stable key even on a device that has never made a backup.
            val _ = when (type) {
                StoredType.MANGA -> database.release_lifecycleQueries.trackManga(ownerId, chapterId)
                StoredType.NOVELS -> database.release_lifecycleQueries.trackNovel(ownerId, chapterId)
            }
            currentCoverage(type, ownerId, chapterId, url)
        }

    private suspend fun currentCoverage(type: StoredType, ownerId: Long, chapterId: Long, url: String): CoverageEdit? {
        fun edit(name: String, key: String, origin: String?, revision: Long?, value: String?) =
            CoverageEdit(type, ownerId, chapterId, url, name, key, origin, revision, chapterCoverage(value))
        return when (type) {
            StoredType.MANGA -> queries.mangaCoverage(chapterId, ownerId, url, ::edit)
            StoredType.NOVELS -> queries.novelCoverage(chapterId, ownerId, url, ::edit)
        }.awaitAsOneOrNull()
    }

    override suspend fun setCoverage(expected: CoverageEdit, coverage: ChapterCoverage?): CoverageEdit? =
        database.transactionWithResult {
            val (type, owner, id, url) = expected
            val value = coverage?.encoded
            if (chapterCoverage(value) != coverage || currentCoverage(type, owner, id, url) != expected) {
                return@transactionWithResult null
            }
            database.release_referenceQueries.ensureWriter()
            database.recordReleaseEdit(type, owner, url, "coverage", value, cleared = value == null)
            currentCoverage(type, owner, id, url)?.takeIf { it.coverage == coverage && it != expected }
        }

    override suspend fun report(type: StoredType): List<CopyMarkReport> {
        return when (type) {
            StoredType.NOVELS -> queries.reportNovel { title, source, url, name, number, scanlator, group ->
                CopyMarkReport(title, source, url, name, number, scanlator, markOf(group))
            }
            StoredType.MANGA -> queries.reportManga { title, source, url, name, number, scanlator, group ->
                CopyMarkReport(title, source.toString(), url, name, number, scanlator, markOf(group))
            }
        }.awaitAsList()
    }

    private fun row(ownerId: Long, url: String, group: Long?) = ChapterCopyMark(ownerId, url, markOf(group))

    // The column holds null for the one mark that predates a second one naming no group.
    private fun markOf(group: Long?): CopyMark = group?.let(::copyMarkOf) ?: CopyMark.NeverSkip

    private fun groupOf(mark: CopyMark): Long? = mark.takeUnless { it == CopyMark.NeverSkip }?.toStoredValue()

    private fun byOwner(rows: List<ChapterCopyMark>) =
        rows.groupBy { it.ownerId }.mapValues { (_, owned) -> owned.associate { it.url to it.mark } }
}
