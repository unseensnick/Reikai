package reikai.domain.manga

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.byChapterId
import reikai.domain.chapter.loadedMarks
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.MergeGroupRepository
import reikai.domain.merge.MergedChapterUnitRepository.GroupStitch
import reikai.domain.merge.MergedGroupStitcher
import reikai.domain.merge.RankedMember
import reikai.domain.merge.TrackedNumbers
import reikai.domain.merge.rankingStamps
import reikai.domain.merge.storedUnitsOf
import reikai.domain.merge.trackedEdition
import reikai.domain.merge.withCopyMarks
import reikai.domain.merge.withLanguages
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.source.service.SourceManager

/**
 * The manga half of keeping a merge group's stored stitch current, and the only place manga chapters
 * are stitched at all. Chapters are loaded WITHOUT the scanlator filter: an excluded scanlator is a
 * display choice, and the stored copy ranking lets a reader skip its rows and fall to the next source,
 * so excluding one needs no restitch.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesIntoSet(AppScope::class)
class MangaGroupStitcher(
    private val mergeGroupRepository: MergeGroupRepository,
    private val getMangaWithChapters: GetMangaWithChapters,
    private val mergeManager: MangaMergeManager,
    private val sourceManager: SourceManager,
    private val reikaiLibraryPreferences: ReikaiLibraryPreferences,
    private val copyMarks: ChapterCopyMarkRepository,
) : MergedGroupStitcher {

    override val contentType = ContentType.MANGA

    override suspend fun stitch(groupId: Long): GroupStitch {
        val group = load(groupId) ?: return GroupStitch(emptyList(), emptyMap())
        // True gallery sources (E-Hentai / ExHentai / nhentai / Pururin / 8Muses / HentaiFox / AsmHentai)
        // treat each chapter as a whole standalone gallery numbered 1, so exempt them from cross-source
        // number dedup: merging two keeps both instead of collapsing on "1".
        val sources = group.sourceIdByManga.values.distinct().associateWith { sourceManager.getOrStub(it) }
        val gallerySourceMangaIds = group.sourceIdByManga
            .filterValues { sourceId -> GallerySources.isGallerySource(sourceId) { sources[sourceId] } }
            .keys
        val merged = ChapterAggregation.merge(
            // The stitched order follows each source's own, so that order is stated here rather than
            // left to whatever the rows come back in: the chapter query carries no ORDER BY.
            group.chaptersBySource.mapValues { (_, chapters) -> chapters.sortedBy { it.sourceOrder } },
            group.sourceIdByManga,
            reikaiLibraryPreferences.preferredMangaSources.get(),
            gallerySourceMangaIds,
            group.memberRanking,
            copyMarks.loadedMarks(StoredType.MANGA, group.chaptersBySource.keys)
                .byChapterId(group.chaptersBySource.values.flatten(), { it.mangaId }, { it.url }, { it.id }),
            sourceLanguages = group.sourceIdByManga.mapValues { ChapterLanguage(sources.getValue(it.value).lang) },
        )
        val units = storedUnitsOf(
            chapters = group.chaptersBySource.values.flatten(),
            merged = merged,
            id = { it.id },
            name = { it.name },
            number = { it.chapterNumber },
            order = { it.sourceOrder },
        )
        // Saved so the library ranks members without re-reading every member chapter on each write.
        val counts = group.chaptersBySource.mapValues { (_, chapters) ->
            ChapterAggregation.recognizedChapterCount(chapters).toLong()
        }
        return GroupStitch(units, counts)
    }

    override suspend fun trackedNumbers(
        groupId: Long,
        stitch: List<ChapterUnit>,
        wasRead: Set<Long>,
    ): TrackedNumbers {
        val group = load(groupId) ?: return TrackedNumbers()
        val trunk = ChapterAggregation.ranking.walkOrder(
            group.chaptersBySource,
            group.sourceIdByManga,
            reikaiLibraryPreferences.preferredMangaSources.get(),
            group.memberRanking,
        ).firstOrNull()?.memberId
        val chapters = group.chaptersBySource[trunk].orEmpty()
        val languages = group.sourceIdByManga.values.distinct().associateWith {
            ChapterLanguage(sourceManager.getOrStub(it).lang)
        }
        val marks = copyMarks.loadedMarks(StoredType.MANGA)
        return trackedEdition(
            chapters,
            group.chaptersBySource.values,
            stitch,
            Chapter::id,
            Chapter::sourceOrder,
            { marks[it.mangaId]?.get(it.url) },
            Chapter::name,
            Chapter::chapterNumber,
            { languages.getValue(group.sourceIdByManga.getValue(it.mangaId)).resolve(it.match) },
            { it.read || it.id in wasRead },
        )
    }

    /** The ranking stamps, each also naming the members on a gallery source: whether a source is one decides
     *  which chapters pair, and the answer moves when its extension or the gallery switch comes and goes. */
    override suspend fun rankings(): Map<Long, String> =
        stamps(mergeGroupRepository.getRankedMangaMembers(), copyMarks.loadedMarks(StoredType.MANGA))

    // Narrowed before the stamps, so one group's check classifies only its own members' sources
    override suspend fun ranking(groupId: Long): String? {
        val members = mergeGroupRepository.getRankedMangaMembers(groupId)
        return stamps(members, copyMarks.loadedMarks(StoredType.MANGA, members.map { it.memberId }))[groupId]
    }

    private suspend fun stamps(
        members: List<RankedMember<Long>>,
        marks: Map<Long, Map<String, CopyMark>>,
    ): Map<Long, String> {
        val sources = members.map { it.sourceId }.distinct().associateWith { sourceManager.getOrStub(it) }
        val isGallery = sources.mapValues { (id, source) -> GallerySources.isGallerySource(id) { source } }
        val galleries = members.filter { isGallery.getValue(it.sourceId) }.groupBy({ it.groupId }, { it.memberId })
        return rankingStamps(members, reikaiLibraryPreferences.preferredMangaSources.get())
            .mapValues { (groupId, stamp) ->
                galleries[groupId]?.let { "$stamp|${it.sorted().joinToString(",")}" }
                    ?: stamp
            }
            .withLanguages(members, sources.mapValues { ChapterLanguage(it.value.lang) })
            .withCopyMarks(members, marks)
    }

    private class Inputs(
        val chaptersBySource: Map<Long, List<Chapter>>,
        val sourceIdByManga: Map<Long, Long>,
        val memberRanking: List<Long>,
    )

    private suspend fun load(groupId: Long): Inputs? {
        val members = mergeGroupRepository.getFavoriteMembers(contentType, groupId)
        if (members.isEmpty()) return null
        return Inputs(
            chaptersBySource = members.associateWith { getMangaWithChapters.awaitChapters(it) },
            sourceIdByManga = members.associateWith { getMangaWithChapters.awaitManga(it).source },
            memberRanking = mergeManager.overrideRankingMemberIds(members.first()),
        )
    }
}
