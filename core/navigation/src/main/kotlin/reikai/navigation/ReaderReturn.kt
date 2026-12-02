package reikai.navigation

import kotlinx.serialization.Serializable

/**
 * The novel reader a details page was opened from by a link in a chapter, which leaving the page reopens:
 * the chapter on screen at the tap, in the scope it was read in. [position], in hundredths of a percent, is
 * set only where incognito or a search preview saves none to reopen at; a recorded chapter reopens at its
 * saved place instead, which reading on since the tap may have moved. [preview] is whether that reader was
 * still a search preview, which only then reopens as one. Both default, so a route an older build saved
 * without them still decodes.
 */
@Serializable
data class ReaderReturn(
    val novelId: Long,
    val chapterId: Long,
    val sourceScoped: Boolean,
    val position: Long? = null,
    val preview: Boolean = false,
)
