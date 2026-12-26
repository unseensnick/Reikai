package reikai.translate

/**
 * What a chapter's name was [answer]ed, as the series' names files keep it: by what was [asked]
 * ([ChapterNameTranslation.askedOf]), so it is found whatever chapter, engine or setting it was bought under. [key] is its
 * cache row's, for a delete, and [apart] false where it was asked beside the chapter's text.
 */
data class NameAnswer(val asked: String, val answer: String, val key: String, val at: Long, val apart: Boolean)

/**
 * What a series' names files hold, each name's newest answer. [known] are the chapters any was bought for, [since] when
 * those given Translate again were, and [isWhole] is false where a file could not be read, so a name may be missing.
 */
data class KeptNames(
    val byAsked: Map<String, NameAnswer> = emptyMap(),
    val known: Set<Long> = emptySet(),
    val isWhole: Boolean = true,
    val since: Map<Long, Long> = emptyMap(),
) {
    /**
     * The answer to [chapter]'s name, as it was [asked], that counts: bought since Translate again, and where it is
     * wanted [apart] not a name left as it was beside the text, as asking it by itself is there to mend that.
     */
    fun held(chapter: TranslatedChapter, asked: String, apart: Boolean): String? = byAsked[asked]
        ?.takeIf { it.at >= (since[chapter.chapterId] ?: 0) && (!apart || it.apart || it.answer != chapter.nameLine) }
        ?.answer

    /** With [more], answers not filed yet. */
    operator fun plus(more: Collection<NameAnswer>): KeptNames =
        copy(byAsked = (byAsked.values + more).sortedBy { it.at }.associateBy { it.asked })
}
