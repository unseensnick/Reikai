package reikai.domain.migration

import dev.zacsweers.metro.Inject
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import logcat.LogPriority
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.HiddenChapterCarry
import reikai.domain.chapter.chapterNumberKey
import reikai.domain.chapter.isApart
import reikai.domain.chapter.isRecognizedChapterNumber
import reikai.domain.db.Transactions
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.libraryMembershipChanged
import reikai.domain.manga.MangaGroupCategories
import reikai.domain.manga.MangaMergeManager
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
    val hiddenCarry: HiddenChapterCarry,
) {

    /**
     * Keeps separate [to]'s chapters replacing the ones of [from] the user kept separate; one of [to] that has a mark
     * keeps it. A join is not carried: it says two exact chapters are one, often because their numbers disagree, so a
     * chapter found by its number may be another, which it would hide. The numbers are by url.
     */
    suspend fun carryCopyMarks(
        from: EntryId,
        to: EntryId,
        fromNumbers: Map<String, Double>,
        toNumbers: Map<String, Double>,
    ) {
        val type = to.storedType
        val marks = copyMarks.loadedMarks(type, from.rawId)
        if (marks.isEmpty()) return
        val replaced = fromNumbers.urlByNumber()
        copyMarks.restore(
            type,
            toNumbers.urlByNumber().mapNotNull { (number, url) ->
                val mark = marks[replaced[number]]
                val kept = if (mark.isApart) CopyMark.KeepSeparate else mark.takeIf { it == CopyMark.NeverSkip }
                kept?.let { ChapterCopyMark(to.rawId, url, it) }
            },
        )
    }

    /** The chapter each recognised number names, but for a number several share. */
    private fun Map<String, Double>.urlByNumber(): Map<Float, String> =
        entries.filter { isRecognizedChapterNumber(it.value) }.groupBy({ chapterNumberKey(it.value) }, { it.key })
            .filterValues { it.size == 1 }.mapValues { it.value.single() }

    /**
     * Runs [swap] as one transaction, then announces the translate switch it gave [to], which takes the source's reader
     * flags whole: a chapter of [to] already being translated goes by it.
     */
    suspend fun swapping(to: EntryId, transactions: Transactions, swap: suspend () -> Unit) {
        val _ = TranslationSwitch.writing(listOf(to)) {
            transactions.runThrowingOnRollback(swap)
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
