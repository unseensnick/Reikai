package reikai.domain.chapter

/** Compare distinct chapter numbers. Uploading another translation must not change the majority. */
internal class ChapterAlignment(
    before: List<ChapterPosition>,
    after: List<ChapterPosition>,
    leftByNumber: Map<Float, List<ChapterPosition>>,
    new: Map<Float, List<ChapterPosition>>,
) {
    val aligned: Boolean
    val sameText: Boolean
    val majority: Boolean

    init {
        val old = leftByNumber.keys.filter { it.isFinite() && isRecognizedChapterNumber(it.toDouble()) }
        val shared = old.intersect(new.keys)
        val names = before.groupBy({
            releaseTitle(it.name.trim().lowercase())
        }, { chapterNumberKey(it.number) }).mapValues { it.value.distinct() }
        val shifted = mutableSetOf<String>()
        for (label in after) {
            val title = releaseTitle(label.name.trim().lowercase())
            val prior = names[title]?.singleOrNull() ?: continue
            if (title.isNotBlank() && prior != chapterNumberKey(label.number)) shifted += title
        }
        var unchanged = 0
        var conflict = false
        for (key in shared) {
            val left = leftByNumber.getValue(key)
            val right = new.getValue(key)
            val volumes = left.mapNotNullTo(mutableSetOf()) { it.identity.volume }
            val incoming = right.mapNotNullTo(mutableSetOf()) { it.identity.volume }
            if (volumes.isNotEmpty() && incoming.isNotEmpty() && volumes != incoming) conflict = true
            val captions = left.mapTo(hashSetOf()) { it.name.trim().lowercase() }
            if (right.any { it.name.isNotBlank() && it.name.trim().lowercase() in captions }) unchanged++
        }
        majority = shared.size >= 2 && shared.size * 2 > old.size &&
            before.count { chapterNumberKey(it.number) in shared } > before.size / 2
        aligned = majority && !conflict && shifted.size < 2
        sameText = unchanged >= 2 || (unchanged > 0 && unchanged * 2 >= shared.size)
    }
}
