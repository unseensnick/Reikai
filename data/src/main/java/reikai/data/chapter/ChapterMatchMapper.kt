package reikai.data.chapter

import reikai.domain.chapter.ChapterMatch

/** Keep a legacy chapter with no stored evidence free of an allocation on every list read. */
internal fun mapChapterMatch(
    exactNumber: String?,
    volume: String?,
    language: String?,
    coverage: String?,
    readDecision: String?,
    correction: Double?,
): ChapterMatch {
    val explicitUnread = readDecision == "0"
    if (exactNumber == null && volume == null && language == null && coverage == null && !explicitUnread &&
        correction == null
    ) {
        return ChapterMatch.Empty
    }
    return ChapterMatch(exactNumber, volume, language, coverage, explicitUnread, corrected = correction != null)
}
