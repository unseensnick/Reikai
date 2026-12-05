package reikai.presentation.details

import androidx.compose.runtime.Immutable

/**
 * Translating a series' chapters from its details page, novel-only since a manga chapter is images. [translates] is
 * false while no engine is set up, which leaves only deleting a translation already made.
 */
@Immutable
data class DetailsChapterTranslation(
    val translates: Boolean,
    /** Null while nothing is downloaded, which hides Translate downloaded. */
    val translateDownloaded: (() -> Unit)?,
    val translateSelected: (again: Boolean) -> Unit,
    val deleteSelected: () -> Unit,
)
