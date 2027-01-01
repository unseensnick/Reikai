package reikai.domain.novel.interactor

import dev.zacsweers.metro.Inject
import reikai.domain.chapter.ReadingOrder
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.CopyToOpen
import reikai.domain.merge.DownloadTargets
import reikai.domain.merge.GroupChapterFlags
import reikai.domain.merge.GroupViewerFlags
import reikai.domain.merge.MergeScope
import reikai.domain.merge.startedCopies
import reikai.domain.novel.NovelChapterRepository
import reikai.domain.novel.NovelChapterSettings
import reikai.domain.novel.NovelHistoryRepository
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelMergedChapterProvider
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRepository
import reikai.domain.novel.hiddenRows
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.domain.novel.model.readingOrderComparator
import reikai.domain.novel.model.sortedAndFiltered
import reikai.domain.novel.ownersOf

/** A merged novel's chapters in reading order. */
data class NovelGroupChapters(
    val chapters: List<NovelChapter>,
    /** The stored stitch behind [chapters], and every member's chapters, so a caller can ask a
     *  cross-source question (bookmarked anywhere, on disk anywhere) about the copies it stands in for. */
    val stitch: List<ChapterUnit> = emptyList(),
    val pooledChapters: List<NovelChapter> = chapters,
) {
    /** [chapters]' flags across the whole group, as the library's resume and download ask them; twin of
     *  manga's `MergedChapterProvider.Group?.groupFlags`, pinned by MergedResumeDownloadedConformanceTest. */
    fun groupFlags(onDisk: (pooled: List<NovelChapter>) -> Set<Long>) = GroupChapterFlags(
        MergeScope.Group,
        pooledChapters,
        chapters,
        stitch,
        { it.id },
        { it.read },
        { it.bookmark },
    ) { onDisk(pooledChapters) }

    /** The copy a download of each of [chapters] fetches, a copy counting as fetchable while its novel in
     *  [owners] [isInstalled]: the library's bulk download, stitch or none, as manga's `Group.downloadTargets`. */
    inline fun downloadTargets(owners: Map<Long, Novel>, isInstalled: (Novel) -> Boolean): DownloadTargets {
        val installed = owners.filterValues(isInstalled).keys
        return DownloadTargets.of(MergeScope.Group, pooledChapters, chapters, stitch, { it.id }) {
            it.novelId in installed
        }
    }
}

/**
 * [GetNextNovelChapter.readingRows]: [rows] in the reader's scope, plus the group behind them. [pooled] is
 * empty and [copies] null for a novel in no group; [copies] is null in source scope too. [downloadTargets]
 * is the copy each row's download fetches, or none for a row no installed source holds.
 */
data class NovelReadingRows(
    val rows: List<NovelChapter>,
    val memberIds: List<Long>,
    val pooled: List<NovelChapter>,
    val stitch: List<ChapterUnit>,
    val copies: CopyToOpen<NovelChapter>?,
    val downloadTargets: DownloadTargets,
)

/**
 * Novel twin of [tachiyomi.domain.history.interactor.GetNextChapters]: where a novel starts reading,
 * over its own source or across its merge group. Its first unread is pinned by
 * HiddenChapterResumeConformanceTest and MergedResumeDownloadedConformanceTest against manga's library
 * resume, over the shared [ReadingOrder.resumeAt]. Resuming from a recorded chapter is not here, because
 * that rule is shared with manga and lives on the recents surface.
 */
@Inject
class GetNextNovelChapter(
    private val chapterRepository: NovelChapterRepository,
    private val novelRepository: NovelRepository,
    private val novelPreferences: NovelPreferences,
    private val mergeManager: NovelMergeManager,
    private val mergedChapterProvider: NovelMergedChapterProvider,
    private val groupSettings: NovelChapterSettings,
    private val history: NovelHistoryRepository,
) {
    private suspend fun listedChapters(novelId: Long) =
        chapterRepository.getByNovelId(novelId, applyScanlatorFilter = true)

    /**
     * The group's chapters as one cross-source list, the same one the details "All" view shows. Ordered
     * by the group's shared chapter sort, ascending, which is the order its reader pages in; a merged list
     * is restamped to the stitch first, so the default "by source order" reads that cross-source order
     * rather than interleaving the sources.
     */
    suspend fun groupChapters(novelId: Long): NovelGroupChapters {
        val order = readingOrder(novelId)
        val memberIds = mergeManager.computeRelatedIds(novelId).toList()
        if (memberIds.size <= 1) {
            return NovelGroupChapters(listedChapters(novelId).sortedWith(order))
        }
        val pooled = memberIds.flatMap { listedChapters(it) }
        // The stored stitch, which is the cross-source reading order. A chapter number is not: it is
        // whatever its own source counted, so two sources of one novel disagree.
        val stitch = mergedChapterProvider.stitchOf(novelId)
        val unified = mergedChapterProvider.merged(pooled, stitch).sortedWith(order)
        return NovelGroupChapters(
            chapters = unified,
            stitch = stitch,
            pooledChapters = pooled,
        )
    }

    /**
     * The rows [novelId]'s reader lists in its scope, unsorted. Group scope lists the group's unified rows,
     * each merged row swapped for the copy a tap opens, so a row is read from disk when any copy is there
     * and from a source [isInstalled] answers for when its own is gone; source scope lists the novel's own
     * rows. [downloadedIds] answers disk membership per owning novel.
     */
    suspend fun readingRows(
        novelId: Long,
        sourceScoped: Boolean,
        isInstalled: suspend (Novel) -> Boolean,
        pinnedId: Long? = null,
        downloadedIds: (List<NovelChapter>, Map<Long, Novel>) -> Set<Long>,
    ): NovelReadingRows {
        // Both scopes need the group: whether the story has been read is not a property of the row.
        val ids = mergeManager.computeRelatedIds(novelId).toList()
        val pooled = if (ids.size <= 1) emptyList() else ids.flatMap { listedChapters(it) }
        val stitch = if (pooled.isEmpty()) emptyList() else mergedChapterProvider.stitchOf(novelId)
        val memberIds = ids.ifEmpty { listOf(novelId) }
        if (sourceScoped || pooled.isEmpty()) {
            val own = listedChapters(novelId)
            val installed = novelRepository.ownersOf(own).filterValues { isInstalled(it) }.keys
            val fetched = DownloadTargets.of(MergeScope.Source, own, own, stitch, { it.id }) { it.novelId in installed }
            return NovelReadingRows(own, memberIds, pooled, stitch, copies = null, fetched)
        }
        val owners = novelRepository.ownersOf(pooled)
        val installed = owners.filterValues { isInstalled(it) }.keys
        val fetched = DownloadTargets.of(MergeScope.Group, pooled, pooled, stitch, {
            it.id
        }) { it.novelId in installed }
        val copies = CopyToOpen(
            MergeScope.Group,
            pooled,
            stitch,
            { it.id },
            downloadedIds(pooled, owners),
            fetched,
            pinnedId,
            startedCopies(pooled, stitch, { it.id }, { it.read }, { it.lastTextProgress > 0 }) {
                ids.flatMap { history.getHistoryByNovelId(it) }.associate { it.chapterId to it.readAt }
            },
        )
        val rows = copies.inPlaceOf(mergedChapterProvider.merged(pooled, stitch)) { copy, row ->
            copy.copy(sourceOrder = row.sourceOrder)
        }
        return NovelReadingRows(rows, memberIds, pooled, stitch, copies, fetched)
    }

    /** One novel's own chapters, in the order its reader pages through them. The group's list above
     *  spans every source; this is the single-source list a caller projects rows back onto. */
    suspend fun ownSourceChapters(novelId: Long): List<NovelChapter> =
        listedChapters(novelId).sortedWith(readingOrder(novelId))

    /**
     * The group's first unread chapter among those the group's shared chapter filters list, skipping what
     * another of its sources has already read, and what the user hid unless only hidden chapters are
     * left. The filters are the details list's ([sortedAndFiltered]), as the manga library's resume
     * applies its manga's. [downloadedIds] answers disk membership for chapters of the given novels.
     */
    suspend fun awaitFirstUnreadInGroup(
        novelId: Long,
        downloadedOnly: Boolean,
        downloadedIds: (List<NovelChapter>, Map<Long, Novel>) -> Set<Long>,
    ): NovelChapter? {
        val group = groupChapters(novelId)
        val pooled = group.pooledChapters
        val novels = novelRepository.ownersOf(pooled)
        val flags = group.groupFlags { downloadedIds(it, novels) }
        val listed = listedByFilters(novelId, group.chapters, flags, downloadedOnly)
        return ReadingOrder.resumeAt(listed, hiddenAmong(MergeScope.Group, pooled, group.stitch), flags::isRead)
    }

    /**
     * [chapters] the filters keep, still in reading order: the filter's own sort is display order. Read,
     * bookmarked and on disk are [flags]' group answers, so a chapter whose only copy on disk is another
     * source's passes a Downloaded filter: that is the copy the reader opens.
     */
    private suspend fun listedByFilters(
        novelId: Long,
        chapters: List<NovelChapter>,
        flags: GroupChapterFlags<NovelChapter>,
        downloadedOnly: Boolean,
    ): List<NovelChapter> {
        val novel = chapterSettings(novelId) ?: return chapters
        val kept = chapters.sortedAndFiltered(novel, novelPreferences, flags.downloadedIds, flags.marks, downloadedOnly)
            .mapTo(HashSet()) { it.id }
        return chapters.filter { it.id in kept }
    }

    /** What [hiddenRows] hides of [chapters], each copy keyed by the source of its own novel. */
    suspend fun hiddenAmong(
        scope: MergeScope,
        chapters: List<NovelChapter>,
        stitch: List<ChapterUnit>,
    ): (NovelChapter) -> Boolean {
        val hidden = novelPreferences.hiddenChapters().get()
        if (hidden.isEmpty()) return { false }
        val owners = novelRepository.ownersOf(chapters)
        return hidden.hiddenRows(scope, chapters, stitch) { owners[it.novelId] }
    }

    /** [novelId]'s chapter sort, ascending, the order its reader pages in. Falls back to source order
     *  for a novel that is no longer stored, which only a stale id reaches. */
    suspend fun readingOrder(novelId: Long): Comparator<NovelChapter> {
        val novel = chapterSettings(novelId) ?: return compareBy { it.sourceOrder }
        return readingOrderComparator(novel, novelPreferences)
    }

    /** [novelId] carrying the chapter settings its merge group shares, the settings owner's, whichever
     *  member it is opened through (GroupChapterSettings). Null for a novel that is no longer stored. */
    suspend fun chapterSettings(novelId: Long): Novel? {
        val novel = novelRepository.getById(novelId) ?: return null
        return groupSettings.shown(novel, mergeManager.computeRelatedIds(novelId).asList())
    }

    /** Where [novelId]'s series keeps its reader flags ([GroupViewerFlags]). */
    suspend fun viewerFlags(novelId: Long): GroupViewerFlags =
        GroupViewerFlags.of(novelId, mergeManager.computeRelatedIds(novelId).asList())

    /** [novelId]'s own row and its series' flags owner's, read once for a reader or read aloud opening it. */
    suspend fun ownReaderRows(novelId: Long): OwnReaderRows {
        val flags = viewerFlags(novelId)
        val opened = novelRepository.getById(novelId)
        val owner = if (flags.ownerId == novelId) opened else novelRepository.getById(flags.ownerId)
        return OwnReaderRows(flags, opened, owner)
    }
}

/** What [GetNextNovelChapter.ownReaderRows] reads: the [opened] novel, and the [owner] whose viewer flags it reads by. */
data class OwnReaderRows(val flags: GroupViewerFlags, val opened: Novel?, val owner: Novel?)
