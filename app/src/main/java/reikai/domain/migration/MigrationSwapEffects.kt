package reikai.domain.migration

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import logcat.LogPriority
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.HiddenChapterCarry
import reikai.domain.chapter.isApart
import reikai.domain.db.Transactions
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.HideSeries
import reikai.domain.library.StoredType
import reikai.domain.library.libraryMembershipChanged
import reikai.domain.manga.MangaGroupCategories
import reikai.domain.manga.MangaMergeManager
import reikai.domain.merge.EntryMergeManager
import reikai.domain.novel.NovelGroupCategories
import reikai.domain.novel.NovelMergeManager
import reikai.domain.track.source.SourceTrackerDispatcher
import reikai.domain.translate.TranslationSwitch
import tachiyomi.core.common.util.system.logcat

/**
 * What both migrate engines do around their favourite swap ([swapping]) and, once it has committed, outside its
 * transaction so none of it can roll the swap back ([afterSwap]). Both entries' cover colours move store there, as
 * a colour otherwise moves only on a cover load, and a replaced entry may never load again. The swap already
 * happened, so a Stop does not cut these short and a failed step is logged rather than failing the row, whose
 * Retry would migrate the entry again.
 */
@Inject
class MigrationSwapEffects(
    private val mangaCategories: MangaGroupCategories,
    private val novelCategories: NovelGroupCategories,
    private val mangaMerge: MangaMergeManager,
    private val novelMerge: NovelMergeManager,
    private val sourceTracker: SourceTrackerDispatcher,
    private val copyMarks: ChapterCopyMarkRepository,
    private val hiddenCarry: HiddenChapterCarry,
) {

    internal fun hiddenIn(type: StoredType, source: String): (url: String) -> Boolean {
        val marks = hiddenCarry.sourceMarks(type)
        return { url -> marks(source, url) }
    }

    /** Keep existing target decisions. A manual join identifies its original releases only. */
    internal suspend fun carryChapterMarks(
        from: EntryId,
        to: EntryId,
        fromSource: String,
        toSource: String,
        matches: List<ChapterTransfer>,
        originalUrls: List<String>,
        replace: Boolean,
    ) {
        if (matches.isEmpty()) return
        val type = to.storedType
        // A reused address cannot say which release owned its mark.
        val owners = originalUrls.groupingBy { it }.eachCount()
        val replacements = matches.filter {
            it.unique && owners[it.from.url] == 1
        }.associate { it.from.url to it.to.url }
        hiddenCarry.await(type, fromSource, toSource, replacements)
        if (!replace) return
        val marks = copyMarks.loadedMarks(type, from.rawId)
        if (marks.isEmpty()) return
        copyMarks.restore(
            type,
            replacements.mapNotNull { (old, url) ->
                val mark = marks[old]
                val kept = if (mark.isApart) CopyMark.KeepSeparate else mark.takeIf { it == CopyMark.NeverSkip }
                kept?.let { ChapterCopyMark(to.rawId, url, it) }
            },
        )
    }

    /**
     * Runs [swap], which answers whether the library rows were written, as one transaction with [carryNotes] before it,
     * so a failed swap takes the copied notes and any merge group rewrite back with it; then announces the translate
     * switch it gave [to], which takes the source's reader flags whole: a chapter of [to] already being translated goes
     * by it.
     */
    suspend fun swapping(
        from: EntryId,
        to: EntryId,
        replace: Boolean,
        transactions: Transactions,
        hideSeries: HideSeries,
        carryNotes: suspend () -> Unit,
        swap: suspend () -> Boolean,
    ) {
        val _ = TranslationSwitch.writing(listOf(to)) {
            transactions.runThrowingOnRollback {
                carryNotes()
                hideSeries.keepAcrossSwap(from, to, replace) {
                    check(swap()) { "Migration favorite swap failed ($from -> $to)" }
                }
            }
            true
        }
    }

    /**
     * [categoryIds] is what the category option carried, or null without it; [settingsOwner] the first member of the
     * group [from] was read in, itself when ungrouped, whose settings that series showed.
     */
    suspend fun afterSwap(
        from: EntryId,
        to: EntryId,
        replace: Boolean,
        categoryIds: List<Long>?,
        settingsOwner: Long,
        carriedChapters: Boolean,
        moveReadingTime: suspend () -> Unit,
        removeDownloads: suspend () -> Unit = {},
    ) = withContext(NonCancellable) {
        step("category filing") {
            when (to) {
                is EntryId.Manga -> mangaCategories.fileMigrationTarget(to.rawId, categoryIds, mangaMerge)
                is EntryId.Novel -> novelCategories.fileMigrationTarget(to.rawId, categoryIds, novelMerge)
            }
        }
        // The swap gave the target alone the old entry's own flags, which its old group may not have shown and the
        // group it was already in does not have
        step("group settings") {
            when (to) {
                is EntryId.Manga -> mangaMerge.alignGroup(to.rawId, settingsOwner)
                is EntryId.Novel -> novelMerge.alignGroup(to.rawId, settingsOwner)
            }
        }
        step("library state") {
            if (replace) sourceTracker.libraryMembershipChanged(from, inLibrary = false, tellSource = false)
            sourceTracker.libraryMembershipChanged(to, inLibrary = true, tellSource = false)
        }
        step("reading time") { moveReadingTime() }
        step("source tracker") { sourceTracker.migrated(from, to, replace, carriedChapters) }
        step("download removal") { removeDownloads() }
    }

    private inline fun step(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Migration $name failed after the swap committed" }
        }
    }
}

/**
 * Keeps [from]'s merge [group], read before the swap, whole: [to] takes its place on a [replace], or joins on a copy.
 * For manual and same-title groups, both types alike, inside the swap's transaction.
 */
internal suspend fun EntryMergeManager.followMigration(from: Long, to: Long, group: LongArray, replace: Boolean) {
    if (replace) {
        replaceInGroup(from, to)
    } else if (group.size > 1) {
        merge(group.toList() + to)
    }
}
