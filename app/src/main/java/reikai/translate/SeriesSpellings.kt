package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.merge.EntryMergeManager
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelMergedChapterProvider
import reikai.domain.translate.EntryTranslationSettingsRepository
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.appliesTo
import reikai.domain.translate.listedNames
import reikai.domain.translate.readInto
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The names a series' requests list, in the spellings its merged series prefers, and what it learns, for either type:
 * for a translation into one language, whose names alone are listed beside the user's own ([readInto]).
 */
interface SeriesSpellings {
    /** All of [series]' names as its requests list them ([listedNames]), its group and their order read anew. */
    suspend fun listed(series: EntryId, to: String): List<GlossaryTerm>

    /**
     * Those of [listed] no user spelled, in any member: all a text may be told whose answer series outside the merge
     * share.
     */
    suspend fun learned(series: EntryId, to: String): List<GlossaryTerm>

    /** [listed] with every name learned or edited since, under the group and order it last read: cheap to ask often. */
    suspend fun listedNow(series: EntryId, to: String): List<GlossaryTerm>

    /** Whether [series] learns the names met in its text, as it is set now. */
    suspend fun learns(series: EntryId): Boolean

    /** Keeps [names] as learned for [series], each for its own language, never over one it has. */
    suspend fun learn(series: EntryId, names: List<GlossaryTerm>)
}

/**
 * What a request of a run on [series] into [to] sent now lists: the user's own terms as [planned], since they are swapped into the
 * run's text and are in its keys, and every other name as it is known now, as a learned one, which is in no key.
 */
suspend fun SeriesSpellings.namesNow(
    series: EntryId,
    to: String,
    planned: List<GlossaryTerm>,
): List<GlossaryTerm> {
    val users = planned.filter { it.isUsers }
    val held = users.mapTo(HashSet()) { it.source }
    return users + listedNow(series, to).filter { it.source !in held && it.appliesTo(GlossaryUses.SWAP) }
        .map { it.copy(learned = true, locked = false) }
}

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class MergedSpellings(
    private val glossary: GlossaryRepository,
    private val settings: EntryTranslationSettingsRepository,
    private val mangaGroups: MangaMergeManager,
    private val novelGroups: NovelMergeManager,
    private val mangaChapters: MergedChapterProvider,
    private val novelChapters: NovelMergedChapterProvider,
    @AppCoroutineScope appScope: CoroutineScope,
) : SeriesSpellings {

    // [ranked] once its members disagreed, as ranking reads all their chapters; [names], and the
    // terms of [users]' own entries in any member, as of the glossaries' [version]
    private class Known(
        val group: List<Long>,
        val ranked: List<Long>?,
        val version: Long,
        val names: List<GlossaryTerm>,
        val users: Set<String>,
    )

    // By the language read into too, as each has its own learned names
    private val known = ConcurrentHashMap<Pair<EntryId, String>, Known>()

    // Every write of a glossary, whichever series it is of
    private val version = AtomicLong()

    init {
        appScope.launch { glossary.userTermsChanged.collect { version.incrementAndGet() } }
    }

    override suspend fun listed(series: EntryId, to: String): List<GlossaryTerm> = read(series, to, held = null).names

    override suspend fun learned(series: EntryId, to: String): List<GlossaryTerm> = read(series, to, held = null)
        .let { known -> known.names.filter { it.source !in known.users } }

    override suspend fun listedNow(series: EntryId, to: String): List<GlossaryTerm> {
        val held = known[series to to]
        return if (held?.version == version.get()) held.names else read(series, to, held).names
    }

    override suspend fun learns(series: EntryId): Boolean =
        settings.settingsOf(series.storedType, listOf(series.rawId))[series.rawId]?.learnNames != false

    override suspend fun learn(series: EntryId, names: List<GlossaryTerm>) {
        glossary.learn(series.storedType, series.rawId, names)
        val _ = version.incrementAndGet()
    }

    private suspend fun read(series: EntryId, to: String, held: Known?): Known {
        // Before the read, so a write beside it has the next request read again
        val at = version.get()
        // A chapter is still translated where the group cannot be read
        return runCatchingCancellable {
            val group = held?.group ?: managerOf(series).computeRelatedIds(series.rawId).toList()
            val terms = glossary.termsOf(series.storedType, group).mapValues { (_, terms) -> terms.readInto(to) }
            val ranked = held?.ranked ?: if (disagrees(terms.values)) rankedOf(series, group) else null
            val own = terms[series.rawId].orEmpty()
            val names = if (group.size < 2) own else listedNames(own, (ranked ?: group).map { terms[it].orEmpty() })
            Known(group, ranked, at, names, usersOf(terms.values.flatten())).also { known[series to to] = it }
        }.getOrElse {
            logcat(LogPriority.WARN, it) { "A merged series' names could not be read" }
            held ?: glossary.terms(series.storedType, series.rawId).readInto(to)
                .let { own -> Known(listOf(series.rawId), null, at, own, usersOf(own)) }
        }
    }

    private fun usersOf(terms: List<GlossaryTerm>) = terms.filter { it.isUsers }.mapTo(HashSet()) { it.source }

    private suspend fun rankedOf(series: EntryId, group: List<Long>): List<Long> {
        val order = managerOf(series).overrideRankingMemberIds(series.rawId)
        return when (series.storedType) {
            StoredType.MANGA -> mangaChapters.rankedMemberIds(group, order)
            StoredType.NOVELS -> novelChapters.rankedMemberIds(group, order)
        }
    }

    private fun disagrees(glossaries: Collection<List<GlossaryTerm>>) =
        glossaries.flatten().groupBy { it.source }.values
            .any { entries -> entries.distinctBy { it.target.trim() }.size > 1 }

    private fun managerOf(series: EntryId): EntryMergeManager = when (series.storedType) {
        StoredType.MANGA -> mangaGroups
        StoredType.NOVELS -> novelGroups
    }
}
