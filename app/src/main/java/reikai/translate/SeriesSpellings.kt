package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.entry.idsOf
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.merge.EntryMergeManager
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelMergedChapterProvider
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NameSpellings
import reikai.domain.translate.groupSpellings
import reikai.domain.translate.readInto
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat

/** How each series spells the names the other members of its merged series spell another way, for either type. */
interface SeriesSpellings {
    /** The members of the merged series [series] is shown in, itself among them; itself alone where it is not merged. */
    suspend fun groupOf(series: EntryId): List<EntryId>

    /** Of [series], those a name is respelled for in a text read in [to], in a few reads however many texts. */
    suspend fun of(series: Collection<EntryId>, to: String): Map<EntryId, NameSpellings>
}

suspend fun SeriesSpellings.of(series: EntryId, to: String): NameSpellings =
    of(listOf(series), to)[series] ?: NameSpellings()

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

    override suspend fun groupOf(series: EntryId): List<EntryId> {
        val type = series.storedType
        return orElse(listOf(series)) {
            managerOf(type).computeRelatedIds(series.rawId).map { EntryId.of(type, it) }
        }
    }

    override suspend fun of(series: Collection<EntryId>, to: String): Map<EntryId, NameSpellings> =
        orElse(emptyMap()) {
            StoredType.entries.flatMap { of(it, series.idsOf(it).distinct(), to).entries }.associate { it.toPair() }
        }

    // A text whose names cannot be settled now is still shown, as it was answered
    private inline fun <T> orElse(unsettled: T, read: () -> T): T = runCatchingCancellable(read).getOrElse {
        logcat(LogPriority.WARN, it) { "A merged series' names could not be read" }
        unsettled
    }

    private suspend fun of(type: StoredType, ids: List<Long>, to: String): Map<EntryId, NameSpellings> {
        if (ids.isEmpty()) return emptyMap()
        val manager = managerOf(type)
        // One series alone is asked for by its own row, never by every membership there is
        val related = ids.singleOrNull()?.let { listOf(manager.computeRelatedIds(it).toList()) }
            ?: manager.relatedIdsOf(ids).values
        val groups = related.filter { it.size > 1 }.distinct()
        if (groups.isEmpty()) return emptyMap()
        val terms = glossary.termsOf(type, groups.flatten()).mapValues { (_, held) -> held.readInto(to) }
        return groups.filter { group -> disagrees(group.mapNotNull(terms::get)) }.flatMap { group ->
            // Ranking reads every member's chapters, so only for a group with a name to settle
            val order = manager.overrideRankingMemberIds(group.first())
            val ranked = when (type) {
                StoredType.MANGA -> mangaChapters.rankedMemberIds(group, order)
                StoredType.NOVELS -> novelChapters.rankedMemberIds(group, order)
            }
            groupSpellings(ranked.map { it to terms[it].orEmpty() }).entries
        }.associate { (id, spellings) -> EntryId.of(type, id) to spellings }
    }

    private fun disagrees(glossaries: List<List<GlossaryTerm>>) =
        glossaries.size > 1 && glossaries.flatten().groupBy { it.source }.values
            .any { own -> own.distinctBy { it.target.trim() }.size > 1 }

    private fun managerOf(type: StoredType): EntryMergeManager = when (type) {
        StoredType.MANGA -> mangaGroups
        StoredType.NOVELS -> novelGroups
    }
}

/**
 * [text], a translation into [to] of a text that [holds] some of the group's terms, as it is shown: its names in the
 * spelling the merged series prefers. Left as it is in a script without spaces, where a name is met inside other words.
 */
fun NameSpellings.respell(text: String, to: String, holds: (term: String) -> Boolean): String =
    if (isEmpty || !TranslationSegments.isSpaced(to)) text else GlossarySwap.renamed(text, swapsFor(holds))

/** [respell] by the [original] itself, a unit or a name as an engine is sent it. */
fun NameSpellings.respell(text: String, original: String, to: String): String {
    val plain = TranslationSegments.plainOf(original)
    return respell(text, to) { it in plain }
}
