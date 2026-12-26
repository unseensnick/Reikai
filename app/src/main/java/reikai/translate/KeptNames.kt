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
 * What a series' names files hold. [own] is what was asked in the entries each chapter is in, with when its newest was
 * answered, [since] when those given Translate again were, and [isWhole] is false where a file could not be read, so a
 * name may be missing; one corrupt for a day holds none that could still come back.
 */
data class KeptNames(
    val byAsked: Map<String, List<NameAnswer>> = emptyMap(),
    val own: Map<Long, Map<String, Long>> = emptyMap(),
    val isWhole: Boolean = true,
    val since: Map<Long, Long> = emptyMap(),
) {
    /**
     * The answer to [chapter]'s name, as it was [asked], that counts: bought since Translate again and no older than its
     * own newest, one that translates before one left as it was, as that may be another chapter's. Where it is wanted
     * [apart] not a name left as it was beside the text, as asking it by itself is there to mend that.
     */
    fun held(chapter: TranslatedChapter, asked: String, apart: Boolean): NameAnswer? {
        val from = maxOf(since[chapter.chapterId] ?: 0, own[chapter.chapterId]?.get(asked) ?: 0)
        fun NameAnswer.translates() = ChapterNameTranslation.shown(chapter.nameLine, answer) != null
        return byAsked[asked].orEmpty()
            .filter { it.at >= from && (!apart || it.apart || it.translates()) }
            .maxWithOrNull(compareBy({ it.translates() }, { it.at }))
    }

    /** With [more], answers not filed yet. */
    operator fun plus(more: Collection<NameAnswer>): KeptNames =
        copy(byAsked = (byAsked.values.flatten() + more).groupBy { it.asked })

    companion object {
        /** What was asked in [entries], each with when the newest of them was answered. */
        fun newest(entries: List<Pair<String, Long>>): Map<String, Long> =
            entries.sortedBy { (_, at) -> at }.toMap()
    }
}
