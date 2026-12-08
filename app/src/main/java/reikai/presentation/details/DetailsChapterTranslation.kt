package reikai.presentation.details

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.Flow
import reikai.novel.translate.TranslatedChapter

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
)

/** Of a details list's chapters as they change, those translated whole, each to its name translated (blank for none). */
typealias FinishedOf = (Flow<List<TranslatedChapter>>) -> Flow<Map<Long, String>>

/** The rows of [finished] chapters, each to its name translated, marked as translated whole. */
internal fun EntryDetailsScreenState.withFinished(finished: Map<Long, String>): EntryDetailsScreenState {
    if (finished.isEmpty() || this !is EntryDetailsScreenState.Loaded) return this
    val items = chapters.items.map { item ->
        if (item !is EntryChapterListItem.Chapter) return@map item
        finished[item.id]?.let { item.copy(translatedName = it) } ?: item
    }
    return copy(chapters = chapters.copy(items = items))
}
