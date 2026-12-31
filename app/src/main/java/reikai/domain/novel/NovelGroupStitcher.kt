package reikai.domain.novel

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.ChapterNumberOverrideRepository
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
import reikai.domain.merge.withCorrections
import reikai.domain.merge.withLanguages
import reikai.domain.novel.model.NovelChapter
import reikai.novel.source.NovelSourceManager

/**
 * The novel half of keeping a merge group's stored stitch current. Twin of
 * [reikai.domain.manga.MangaGroupStitcher], pinned by MergedTrunkConformanceTest,
 * MergedStitchReconcileTest and TrackedChapterNumberConformanceTest; the novel stitch reads no scanlator
 * filter and has no gallery notion, so this side only differs in where the chapters and the source
 * ranking come from.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesIntoSet(AppScope::class)
class NovelGroupStitcher(
    private val mergeGroupRepository: MergeGroupRepository,
    private val novelRepository: NovelRepository,
    private val chapterRepository: NovelChapterRepository,
    private val mergeManager: NovelMergeManager,
    private val reikaiLibraryPreferences: ReikaiLibraryPreferences,
    private val chapterNumberOverrides: ChapterNumberOverrideRepository,
    private val copyMarks: ChapterCopyMarkRepository,
    private val sourceManager: NovelSourceManager,
) : MergedGroupStitcher {

    override val contentType = ContentType.NOVELS

    override suspend fun stitch(groupId: Long): GroupStitch {
        val group = load(groupId) ?: return GroupStitch(emptyList(), emptyMap())
        val languages = languagesOf(group.sourceIdByNovel.values)
        val merged = NovelChapterAggregation.merge(
            group.chaptersByNovel,
            group.sourceIdByNovel,
            reikaiLibraryPreferences.preferredNovelSources.get(),
            group.memberRanking,
            group.corrections,
            copyMarks.loadedMarks(StoredType.NOVELS, group.chaptersByNovel.keys)
                .byChapterId(group.chaptersByNovel.values.flatten(), { it.novelId }, { it.url }, { it.id }),
            sourceLanguages = group.sourceIdByNovel.mapValues { languages.getValue(it.value) },
        )
        val units = storedUnitsOf(
            chapters = group.chaptersByNovel.values.flatten(),
            merged = merged,
            id = { it.id },
            name = { it.name },
            number = { it.chapterNumber },
            order = { it.sourceOrder },
        )
        // No counts: the novel stitch ranks members on row count, which the library row already carries.
        return GroupStitch(units, recognizedCounts = emptyMap())
    }

    override suspend fun trackedNumbers(
        groupId: Long,
        stitch: List<ChapterUnit>,
        wasRead: Set<Long>,
    ): TrackedNumbers {
        val group = load(groupId) ?: return TrackedNumbers()
        val trunk = NovelChapterAggregation.ranking.walkOrder(
            group.chaptersByNovel,
            group.sourceIdByNovel,
            reikaiLibraryPreferences.preferredNovelSources.get(),
            group.memberRanking,
        ).firstOrNull()?.memberId
        val chapters = group.chaptersByNovel[trunk].orEmpty()
        val corrected = buildMap<Long, Double?> {
            group.chaptersByNovel.values.forEach {
                putAll(NovelChapterAggregation.carriedCorrections(it, group.corrections))
            }
        }
        val marks = copyMarks.loadedMarks(StoredType.NOVELS)
        val languages = languagesOf(group.sourceIdByNovel.values)
        return trackedEdition(
            chapters,
            group.chaptersByNovel.values,
            stitch,
            NovelChapter::id,
            NovelChapter::sourceOrder,
            { marks[it.novelId]?.get(it.url) },
            NovelChapter::name,
            // An explicit null means another chapter took this position.
            { corrected.getOrDefault(it.id, it.chapterNumber) ?: -1.0 },
            { languages.getValue(group.sourceIdByNovel.getValue(it.novelId)).resolve(it.match) },
            { it.read || it.id in wasRead },
        )
    }

    override suspend fun rankings(): Map<Long, String> =
        stamps(mergeGroupRepository.getRankedNovelMembers()) { copyMarks.loadedMarks(StoredType.NOVELS) }

    // Narrowed before the stamps, so one group's check reads no other group's marks
    override suspend fun ranking(groupId: Long): String? {
        val members = mergeGroupRepository.getRankedNovelMembers(groupId)
        return stamps(members) { ids -> copyMarks.loadedMarks(StoredType.NOVELS, ids) }[groupId]
    }

    private suspend fun stamps(
        members: List<RankedMember<String>>,
        marksOf: suspend (List<Long>) -> Map<Long, Map<String, CopyMark>>,
    ): Map<Long, String> {
        val ids = members.map { it.memberId }
        val corrections = chapterNumberOverrides.getByOwners(StoredType.NOVELS, ids)
        return rankingStamps(members, reikaiLibraryPreferences.preferredNovelSources.get())
            .withLanguages(members, languagesOf(members.map { it.sourceId }))
            .withCopyMarks(members, marksOf(ids))
            .withCorrections(members, corrections)
    }

    private suspend fun languagesOf(ids: Collection<String>) =
        ids.distinct().associateWith { ChapterLanguage(sourceManager.langOf(it)) }

    private class Inputs(
        val chaptersByNovel: Map<Long, List<NovelChapter>>,
        val sourceIdByNovel: Map<Long, String>,
        val memberRanking: List<Long>,
        /** The user's corrected numbers by chapter id. The names the stitch pairs on still show the source's. */
        val corrections: Map<Long, Double>,
    )

    private suspend fun load(groupId: Long): Inputs? {
        val members = mergeGroupRepository.getFavoriteMembers(contentType, groupId)
        if (members.isEmpty()) return null
        val chapters = members.associateWith { chapterRepository.getByNovelId(it) }
        val overrides = chapterNumberOverrides.getByOwners(StoredType.NOVELS, members)
        return Inputs(
            chaptersByNovel = chapters,
            sourceIdByNovel = members.associateWith { novelRepository.getById(it)?.source.orEmpty() },
            // Any member resolves the group for its per-group ranking override (empty = none).
            memberRanking = mergeManager.overrideRankingMemberIds(members.first()),
            corrections = chapters.flatMap { (novelId, own) ->
                own.mapNotNull { chapter -> overrides[novelId]?.get(chapter.url)?.let { chapter.id to it.number } }
            }.toMap(),
        )
    }
}
