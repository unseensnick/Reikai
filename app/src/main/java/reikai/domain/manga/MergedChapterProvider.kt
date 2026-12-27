package reikai.domain.manga

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.chapter.hiddenRows
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.DownloadTargets
import reikai.domain.merge.GroupChapterFlags
import reikai.domain.merge.MergeScope
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.merge.mergeMemberName
import reikai.domain.merge.renderMergedReadingOrder
import reikai.domain.source.isInstalled
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.isLocal

/**
 * One-shot merge group resolver for manga: given an entry, it resolves the whole group and returns the
 * cross-source chapter list in reading order, plus the group's manga keyed by id so the reader can
 * build a per-source page loader. The list is read from the STORED stitch, never stitched here, so the
 * reader, the details screen and the library badge cannot reach different answers. Returns exactly the
 * single-source list when not merged.
 */
@Inject
@SingleIn(AppScope::class)
class MergedChapterProvider(
    private val getMangaWithChapters: GetMangaWithChapters,
    private val mergeManager: MangaMergeManager,
    private val sourceManager: SourceManager,
    private val reikaiLibraryPreferences: ReikaiLibraryPreferences,
    private val reconcile: ReconcileMergedChapters,
) {

    /** The resolved group: every member manga keyed by id, the unified reading-ordered chapters, and
     *  each member's source name for per-source labels (empty when not merged). */
    class Group(
        val mangaById: Map<Long, Manga>,
        val chapters: List<Chapter>,
        val sourceNameByMangaId: Map<Long, String>,
        /** The stored stitch behind [chapters], so a reader acting on a row can reach the group's
         *  other copies of it without matching numbers the sources disagree on. */
        val stitch: List<ChapterUnit> = emptyList(),
        /** Every member's chapters, which is where the copies [chapters] stands in for live. A caller
         *  asking a cross-source question (bookmarked anywhere, on disk anywhere) needs them. */
        val pooledChapters: List<Chapter> = chapters,
    ) {
        val isMerged: Boolean get() = mangaById.size > 1

        /** The copy a download of each of [shown] fetches in [scope], a copy counting as fetchable while
         *  its member's source [isInstalled]. The library and the reader build theirs here, stitch or none. */
        inline fun downloadTargets(
            scope: MergeScope,
            shown: List<Chapter>,
            isInstalled: (Manga) -> Boolean,
        ): DownloadTargets {
            val installed = mangaById.values.filter(isInstalled).mapTo(HashSet()) { it.id }
            return DownloadTargets.of(scope, pooledChapters, shown, stitch, { it.id }) { it.mangaId in installed }
        }
    }

    suspend fun load(anchor: Manga): Group {
        val ids = mergeManager.computeRelatedIds(anchor.id)
        if (ids.size <= 1) {
            return Group(
                mangaById = mapOf(anchor.id to anchor),
                chapters = getMangaWithChapters.awaitChapters(anchor.id, applyScanlatorFilter = true),
                sourceNameByMangaId = emptyMap(),
            )
        }
        val mangaById = ids.associateWith { getMangaWithChapters.awaitManga(it) }
        val chaptersBySource = ids.associateWith { getMangaWithChapters.awaitChapters(it, applyScanlatorFilter = true) }
        val sourceNameByMangaId = mangaById.mapValues { (_, manga) ->
            mergeMemberName(sourceManager.getOrStub(manga.source).name, manga.title, manga.isLocal())
        }
        val pooled = chaptersBySource.values.flatten()
        val stitch = stitchOf(anchor.id)
        val merged = merged(pooled, stitch)
        return Group(
            mangaById = mangaById,
            chapters = merged,
            sourceNameByMangaId = sourceNameByMangaId,
            stitch = stitch,
            pooledChapters = pooled,
        )
    }

    /** The copy a download of each of [rows] of [group] fetches, by row id. */
    suspend fun fetchedCopies(group: Group, rows: List<Chapter>): Map<Long, Chapter> =
        group.downloadTargets(MergeScope.Group, rows) { sourceManager.isInstalled(it.source) }
            .byRow(rows, group.pooledChapters) { it.id }

    /**
     * The group's stored stitch, rebuilt first when it is stale. Empty when the entry is not in a
     * group, which [merged] reads as nothing to merge. Reading it rather than stitching here is what
     * keeps a screen from producing a second answer to the question the library badge asks of the
     * same rows.
     */
    suspend fun stitchOf(anchorId: Long): List<ChapterUnit> =
        mergeManager.groupIdOf(anchorId)?.let { reconcile.currentStitch(ContentType.MANGA, it) }.orEmpty()

    /** [chapterIds] and the other copies of them the group's list shows; empty when the entry is ungrouped. */
    suspend fun copiesOf(anchorId: Long, chapterIds: Collection<Long>): List<ChapterUnit> =
        mergeManager.groupIdOf(anchorId)?.let { reconcile.currentCopies(ContentType.MANGA, it, chapterIds) }.orEmpty()

    /** [chapters] as the merged reading order [stitch] describes. */
    fun merged(chapters: List<Chapter>, stitch: List<ChapterUnit>): List<Chapter> =
        renderMergedReadingOrder(chapters, stitch, { it.id }) { chapter, order -> chapter.copy(sourceOrder = order) }

    /** The member manga ids in trunk order (first = trunk), for ordering the manage-sources rows so the
     *  primary sits on top. Reads each member's whole chapter list, as the stitch does, since a hidden
     *  scanlator is a display choice; [memberRanking] is the caller's already-resolved per-group
     *  override (empty = the global ranking wins). */
    suspend fun rankedMemberIds(memberIds: List<Long>, memberRanking: List<Long>): List<Long> =
        ChapterAggregation.ranking.rankIds(
            memberIds,
            { getMangaWithChapters.awaitChapters(it) },
            { getMangaWithChapters.awaitManga(it).source },
            reikaiLibraryPreferences.preferredMangaSources.get(),
            memberRanking,
        )
}

/** [shown]'s flags across the whole group, as the library's resume and download ask them; a null group
 *  answers each row for itself. Twin of `NovelGroupChapters.groupFlags`, pinned by
 *  MergedResumeDownloadedConformanceTest. */
fun MergedChapterProvider.Group?.groupFlags(
    shown: List<Chapter>,
    onDisk: (pooled: List<Chapter>) -> Set<Long>,
): GroupChapterFlags<Chapter> {
    val pooled = this?.pooledChapters ?: shown
    return GroupChapterFlags(
        MergeScope.Group,
        pooled,
        shown,
        this?.stitch.orEmpty(),
        { it.id },
        { it.read },
        { it.bookmark },
    ) { onDisk(pooled) }
}

/** What [hidden] hides of the group's chapters, asked in [scope]; a null group is [anchor]'s own list. */
fun MergedChapterProvider.Group?.hiddenRows(
    hidden: Set<String>,
    anchor: Manga?,
    scope: MergeScope = MergeScope.Group,
): (Chapter) -> Boolean =
    hidden.hiddenRows(scope, this?.pooledChapters.orEmpty(), this?.stitch.orEmpty()) {
        this?.mangaById?.get(it.mangaId) ?: anchor
    }
