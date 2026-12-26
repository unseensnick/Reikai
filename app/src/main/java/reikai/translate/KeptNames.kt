package reikai.translate

/**
 * What a chapter's name was [answer]ed, as the series' names files keep it: by what was [asked]
 * ([ChapterNameTranslation.askedOf]), so it is found whatever chapter, engine or setting it was bought under. [key] is its
 * cache row's, for a delete, [apart] false where it was asked beside the chapter's text, and [engine] who gave it, by
 * name for the credit, null where that was not kept.
 */
data class NameAnswer(
    val asked: String,
    val answer: String,
    val key: String,
    val at: Long,
    val apart: Boolean,
    val engine: String? = null,
)

/**
 * What a series' names files hold, each name's newest answer asked apart and newest asked beside text. [own] is what was
 * asked in the entries each chapter is in, [since] when those given Translate again were, and [isWhole] is false where a
 * file could not be read, so a name may be missing.
 */
data class KeptNames(
    val byAsked: Map<String, List<NameAnswer>> = emptyMap(),
    val own: Map<Long, Set<String>> = emptyMap(),
    val isWhole: Boolean = true,
    val since: Map<Long, Long> = emptyMap(),
) {
    /**
     * The answer to [chapter]'s name, as it was [asked], that counts: bought since Translate again, and where it is
     * wanted [apart] not a name left as it was beside the text, as asking it by itself is there to mend that.
     */
    fun held(chapter: TranslatedChapter, asked: String, apart: Boolean): NameAnswer? = byAsked[asked].orEmpty()
        .filter {
            it.at >= (since[chapter.chapterId] ?: 0) &&
                (!apart || it.apart || ChapterNameTranslation.shown(chapter.nameLine, it.answer) != null)
        }
        .maxByOrNull { it.at }

    /** With [more], answers not filed yet. */
    operator fun plus(more: Collection<NameAnswer>): KeptNames =
        copy(
            byAsked = (byAsked.values.flatten() + more).sortedBy { it.at }.associateBy { it.asked to it.apart }.values
                .groupBy { it.asked },
        )
}
