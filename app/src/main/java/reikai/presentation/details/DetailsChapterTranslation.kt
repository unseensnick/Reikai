package reikai.presentation.details

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import reikai.translate.TranslatedChapter

/**
 * Translating a series' chapters from its details page. [translates] is false while no engine is set up, which leaves
 * only deleting a translation already made.
 */
@Immutable
data class DetailsChapterTranslation(
    val translates: Boolean,
    /** Null while nothing is downloaded, which hides Translate downloaded. */
    val translateDownloaded: (() -> Unit)?,
    val translateSelected: (again: Boolean) -> Unit,
    val deleteSelected: () -> Unit,
    /** The selected chapters' pages written out as CBZ files; null where a type has its own export (a novel's EPUB). */
    val exportSelected: (() -> Unit)? = null,
)

/** Of a details list's chapters as they change, those translated whole, each to its name translated (blank for none). */
typealias FinishedOf = (Flow<List<TranslatedChapter>>) -> Flow<Map<Long, String>>

/**
 * [finished] of each row's chapter where its translation is kept ([rows], row id to chapter: a row shown from a copy
 * not on the device under the copy that is), by the row, for both types' details lists.
 */
fun FinishedOf.byRow(rows: Flow<List<Pair<Long, TranslatedChapter>>>): Flow<Map<Long, String>> =
    combine(rows, this(rows.map { all -> all.map { it.second } })) { all, done ->
        all.mapNotNull { (row, chapter) -> done[chapter.chapterId]?.let { row to it } }.toMap()
    }

/** The rows of [finished] chapters, each to its name translated, marked as translated whole. */
internal fun EntryDetailsScreenState.withFinished(finished: Map<Long, String>): EntryDetailsScreenState {
    if (finished.isEmpty() || this !is EntryDetailsScreenState.Loaded) return this
    val items = chapters.items.map { item ->
        if (item !is EntryChapterListItem.Chapter) return@map item
        finished[item.id]?.let { item.copy(translatedName = it) } ?: item
    }
    return copy(chapters = chapters.copy(items = items))
}
