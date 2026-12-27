package reikai.presentation.details

import androidx.compose.runtime.Immutable
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import reikai.domain.chapter.ChapterCopyMark
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.CopyMark
import reikai.domain.chapter.LastAnswer
import reikai.domain.chapter.duplicateCopies
import reikai.domain.chapter.isApartInSource
import reikai.domain.chapter.loadedMarks
import reikai.domain.library.StoredType
import reikai.domain.merge.ReconcileMergedChapters
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.i18n.MR

/** The user's marks of one content type, by owner, then chapter url. */
typealias CopyMarks = Map<Long, Map<String, CopyMark>>

/** What the details list marks while it shows duplicates: each copy's set, and the user's own marks. */
@Immutable
data class DuplicateMarks(val copies: Map<Long, List<Long>>, val marks: Map<Long, CopyMark>)

/** A chapter as a copy mark is keyed: its owner and url. */
data class MarkableChapter(val ownerId: Long, val url: String)

/**
 * The details screen's side of the duplicate rule for one content type: the user's marks while "Show
 * duplicate chapters the reader skips" and [skipDuplicates], the type's own reader switch, are both on
 * (with that off the reader skips nothing), and the writes that change them, on [appScope] so leaving
 * the screen does not cut one off. A merged series' stitch reads the marks too, so each write has [reconcile]
 * rebuild it and [reread] the list. [offerUndo] shows the message and answers whether the user took it back.
 */
class DuplicateMarking(
    private val type: StoredType,
    private val repository: ChapterCopyMarkRepository,
    show: Preference<Boolean>,
    skipDuplicates: Preference<Boolean>,
    private val scope: CoroutineScope,
    private val appScope: CoroutineScope,
    private val reconcile: ReconcileMergedChapters,
    private val reread: suspend () -> Unit,
    private val offerUndo: suspend (StringResource) -> Boolean,
) {
    val marks: StateFlow<CopyMarks?> =
        combine(show.changes(), skipDuplicates.changes(), repository.marks(type)) { shown, skipping, marks ->
            marks.takeIf { shown && skipping }
        }.stateIn(
            // Over its model's scope, which outlives the screen, so it reads the marks only while one shows.
            scope,
            SharingStarted.WhileSubscribed(),
            repository.marks(type).value.takeIf { show.get() && skipDuplicates.get() },
        )

    /** The copies dialog's lines while it is open. */
    val openCopies: StateFlow<List<CopyLine>?>
        field = MutableStateFlow<List<CopyLine>?>(null)

    /** Opens the copies dialog over [copies] of [selected] rows, [duplicates] being those shown as copies. */
    fun showCopies(selected: Int, duplicates: Set<Long>, copies: suspend () -> List<ChapterCopy>) {
        scope.launchIO {
            val found = copies()
            openCopies.value = copyLines(found, marksOf(found.map { it.chapter }), selected, duplicates)
        }
    }

    fun closeCopies() {
        openCopies.value = null
    }

    fun keepSeparate(chapters: List<MarkableChapter>) =
        change({ chapters }, MR.strings.chapter_kept_separate) { before ->
            before.mapValues { CopyMark.KeepSeparate }
        }

    /** Makes [chapters], and every chapter joined to one of them earlier, one chapter. One that was kept separate
     *  still matches nothing else by itself, or the match the user split it from would come back. A group keeps its
     *  first key as it grows, or a backup from before would restore as a second one. */
    fun markSame(chapters: suspend () -> List<MarkableChapter>) {
        change({ joinedTo(chapters().toSet()) }, MR.strings.chapter_marked_copy) { before ->
            val key = before.values.filterIsInstance<CopyMark.Group>().minOfOrNull { it.key }
                ?: System.currentTimeMillis()
            before.mapValues { (_, own) -> CopyMark.Group(key, isApart = own.isApartInSource) }
        }
    }

    fun matchAutomatically(chapters: List<MarkableChapter>) =
        change({ chapters }, MR.strings.chapter_matched_automatically) { before -> before.mapValues { null } }

    suspend fun marksOf(chapters: Collection<MarkableChapter>): Map<MarkableChapter, CopyMark?> {
        val byOwner = repository.loadedMarks(type, chapters.map { it.ownerId })
        return chapters.associateWith { byOwner.getValue(it.ownerId)[it.url] }
    }

    private suspend fun joinedTo(chapters: Set<MarkableChapter>): Collection<MarkableChapter> {
        val stored = repository.loadedMarks(type).flatMap { (owner, marks) ->
            marks.map { (url, mark) -> MarkableChapter(owner, url) to mark }
        }
        val groups = stored.filter { (chapter, _) -> chapter in chapters }
            .mapNotNullTo(HashSet()) { (_, mark) -> (mark as? CopyMark.Group)?.key }
        return chapters + stored.filter { (_, mark) -> (mark as? CopyMark.Group)?.key in groups }.map { it.first }
    }

    /** Undo leaves a chapter marked again since as it is, since an older message can outlast a newer change. */
    private fun change(
        chapters: suspend () -> Collection<MarkableChapter>,
        message: StringResource,
        mark: (before: Map<MarkableChapter, CopyMark?>) -> Map<MarkableChapter, CopyMark?>,
    ) {
        val written = appScope.async {
            val before = marksOf(chapters())
            val new = mark(before)
            write(new)
            before to new
        }
        scope.launch {
            val (before, new) = written.await()
            if (!offerUndo(message)) return@launch
            appScope.launchIO {
                val now = marksOf(before.keys)
                write(before.filterKeys { now[it] == new[it] })
            }
        }
    }

    private suspend fun write(marks: Map<MarkableChapter, CopyMark?>) {
        reconcile.afterPass {
            repository.set(
                type,
                marks.mapNotNull { (chapter, mark) -> mark?.let { ChapterCopyMark(chapter.ownerId, chapter.url, it) } },
            )
            marks.filterValues { it == null }.keys.groupBy({ it.ownerId }, { it.url }).forEach { (owner, urls) ->
                repository.clear(type, owner, urls)
            }
        }
        reread()
    }
}

/** The last [duplicateMarks] answer for one screen, since the rule runs several regex passes per chapter. */
internal class DuplicateMarksMemo<T> : LastAnswer<List<T>, CopyMarks, DuplicateMarks>()

/** [DuplicateMarks] over [this] by the arguments both readers pass the rule, so it marks what they skip. */
internal fun <T> List<T>.duplicateMarks(
    marks: CopyMarks,
    numberOf: (T) -> Double,
    nameOf: (T) -> String,
    originOf: (T) -> String?,
    ownerOf: (T) -> Long,
    urlOf: (T) -> String,
    idOf: (T) -> Long,
): DuplicateMarks {
    val markOf = { chapter: T -> marks[ownerOf(chapter)]?.get(urlOf(chapter)) }
    return DuplicateMarks(
        copies = duplicateCopies(numberOf, nameOf, originOf, ownerOf, idOf, markOf),
        marks = mapNotNull { chapter -> markOf(chapter)?.let { idOf(chapter) to it } }.toMap(),
    )
}
