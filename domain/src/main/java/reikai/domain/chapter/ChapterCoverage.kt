package reikai.domain.chapter

import reikai.domain.backup.ReleaseDecision
import reikai.domain.library.StoredType

/** A reader-confirmed part of a chapter or a release covering several whole chapters, inclusive. */
data class ChapterCoverage(val first: Int, val last: Int, val part: Int, val total: Int) {
    val encoded: String get() = "$first:$last:$part:$total"
}

/** Only bounded, canonical decisions may drive a range expansion or a tracker update. */
fun chapterCoverage(value: String?): ChapterCoverage? {
    if (value == null || value.length !in 7..25) return null
    val fields = value.split(':')
    if (fields.size != 4) return null
    val (first, last, part, total) = fields.map { it.toIntOrNull() ?: return null }
    if (first !in 0..9_999_999 || last !in first..9_999_999) return null
    if (first == last) {
        if (total !in 2..1000 || part !in 1..total) return null
    } else if (last - first >= 1000 || part != 1 || total != 1) {
        return null
    }
    return ChapterCoverage(first, last, part, total).takeIf { it.encoded == value }
}

/** The same proof is required for a live release and a local file waiting to return. */
fun ReleaseDecision.validCoverage(): Boolean =
    field == "coverage" && origin.isNotBlank() && revision in 1L..<Long.MAX_VALUE &&
        if (cleared) value == null else chapterCoverage(value) != null

/** The release and revision the editor showed. Undo checks the same evidence as Save. */
data class CoverageEdit(
    val type: StoredType,
    val ownerId: Long,
    val chapterId: Long,
    val url: String,
    val name: String,
    val key: String,
    val origin: String?,
    val revision: Long?,
    val coverage: ChapterCoverage?,
)
