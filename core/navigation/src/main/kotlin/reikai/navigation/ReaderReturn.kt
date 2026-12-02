package reikai.navigation

import kotlinx.serialization.Serializable

/**
 * The novel reader a details page was opened from by a link in a chapter, which leaving the page reopens:
 * the chapter on screen at the tap, in the scope it was read in, at [position] in hundredths of a percent.
 * The position travels with it, since incognito and a search preview save none to reopen at. [preview] is
 * whether that reader was still a search preview, which only then reopens as one; it defaults to false so
 * a route an older build saved without it still decodes.
 */
@Serializable
data class ReaderReturn(
    val novelId: Long,
    val chapterId: Long,
    val sourceScoped: Boolean,
    val position: Long,
    val preview: Boolean = false,
)
