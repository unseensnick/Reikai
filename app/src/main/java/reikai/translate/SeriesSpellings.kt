package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.merge.EntryMergeManager
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelMergedChapterProvider
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.listedNames
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat

/** The names a series' requests list, in the spellings its merged series prefers, for either type. */
interface SeriesSpellings {
    /** [own], all of [series]' names, as its requests list them ([listedNames]); as they are where it is not merged. */
    suspend fun listed(series: EntryId, own: List<GlossaryTerm>): List<GlossaryTerm>
}

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class MergedSpellings(
    private val glossary: GlossaryRepository,
    private val mangaGroups: MangaMergeManager,
    private val novelGroups: NovelMergeManager,
    private val mangaChapters: MergedChapterProvider,
    private val novelChapters: NovelMergedChapterProvider,
) : SeriesSpellings {

    // A chapter is still translated where the group cannot be read
    override suspend fun listed(series: EntryId, own: List<GlossaryTerm>): List<GlossaryTerm> =
        runCatchingCancellable { listedNames(own, membersOf(series)) }.getOrElse {
            logcat(LogPriority.WARN, it) { "A merged series' names could not be read" }
            own
        }

    // Each member's names, best ranked first where that decides anything, as ranking reads all their chapters
    private suspend fun membersOf(series: EntryId): List<List<GlossaryTerm>> {
        val type = series.storedType
        val manager = managerOf(type)
        val group = manager.computeRelatedIds(series.rawId).toList()
        if (group.size < 2) return emptyList()
        val terms = glossary.termsOf(type, group)
        if (!disagrees(terms.values)) return terms.values.toList()
        val order = manager.overrideRankingMemberIds(series.rawId)
        val ranked = when (type) {
            StoredType.MANGA -> mangaChapters.rankedMemberIds(group, order)
            StoredType.NOVELS -> novelChapters.rankedMemberIds(group, order)
        }
        return ranked.map { terms[it].orEmpty() }
    }

    private fun disagrees(glossaries: Collection<List<GlossaryTerm>>) =
        glossaries.flatten().groupBy { it.source }.values
            .any { entries -> entries.distinctBy { it.target.trim() }.size > 1 }

    private fun managerOf(type: StoredType): EntryMergeManager = when (type) {
        StoredType.MANGA -> mangaGroups
        StoredType.NOVELS -> novelGroups
    }
}
