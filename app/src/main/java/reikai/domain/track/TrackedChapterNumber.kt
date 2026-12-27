package reikai.domain.track

import dev.zacsweers.metro.Inject
import reikai.domain.library.ContentType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.EntryMergeManager
import reikai.domain.merge.MergedGroupStitcher
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.merge.TrackedNumbers
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.model.NovelChapter
import tachiyomi.domain.chapter.model.Chapter

/**
 * The number a chapter push sends for a chapter just read: the number of the trunk's copy of the same
 * merged chapter, because a merged series is tracked by the trunk's numbering and a sibling source
 * counts its own way. A merged chapter the trunk has no copy of (a gap-fill), a chapter the stitch did
 * not place and a chapter of an unmerged series keep their own number. Both content types answer here,
 * over the stored stitch rebuilt if stale, so every push site and the delayed queue get one number.
 */
@Inject
class TrackedChapterNumber(
    private val reconcile: ReconcileMergedChapters,
    private val stitchers: Set<MergedGroupStitcher>,
    private val mangaMergeManager: MangaMergeManager,
    private val novelMergeManager: NovelMergeManager,
) {

    /** Each of [chapters]' number, in order; one stitch read per merge group however many there are. */
    suspend fun ofManga(chapters: List<Chapter>): List<Double> =
        of(ContentType.MANGA, mangaMergeManager, chapters.map { Read(it.mangaId, it.id, it.chapterNumber) })

    /** Each of [chapters]' number, in order; one stitch read per merge group however many there are. */
    suspend fun ofNovels(chapters: List<NovelChapter>): List<Double> =
        of(ContentType.NOVELS, novelMergeManager, chapters.map { Read(it.novelId, it.id, it.chapterNumber) })

    private class Read(val entryId: Long, val chapterId: Long, val ownNumber: Double)

    private suspend fun of(contentType: ContentType, mergeManager: EntryMergeManager, reads: List<Read>): List<Double> {
        val groupOf = HashMap<Long, Long?>()
        val groups = HashMap<Long, GroupNumbers>()
        return reads.map { read ->
            if (read.entryId !in groupOf) groupOf[read.entryId] = mergeManager.groupIdOf(read.entryId)
            val groupId = groupOf[read.entryId] ?: return@map read.ownNumber
            groups.getOrPut(groupId) {
                GroupNumbers(reconcile.currentStitch(contentType, groupId)) {
                    stitchers.single { it.contentType == contentType }.trackedNumbers(groupId)
                }
            }.numberOf(read)
        }
    }

    /** One group's answers, loading its chapters only once a read is one of the stitch's. */
    private class GroupNumbers(stitch: List<ChapterUnit>, private val load: suspend () -> TrackedNumbers) {
        private val unitOf = stitch.associate { it.chapterId to it.unit }
        private val copiesOf = stitch.groupBy { it.unit }
        private var numbers: TrackedNumbers? = null

        suspend fun numberOf(read: Read): Double {
            val copies = unitOf[read.chapterId]?.let(copiesOf::getValue) ?: return read.ownNumber
            val numbers = numbers ?: load().also { numbers = it }
            // A chapter the trunk lacks is a gap-fill, which keeps its number.
            return copies.filter { it.chapterId in numbers.trunk }.minByOrNull { it.copyOrder }
                ?.let { numbers.trunk.getValue(it.chapterId) }
                ?: numbers.corrected[read.chapterId]
                ?: read.ownNumber
        }
    }
}
