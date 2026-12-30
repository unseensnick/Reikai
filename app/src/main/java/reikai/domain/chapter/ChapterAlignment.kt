package reikai.domain.chapter

/** Compare distinct chapter numbers. Uploading another translation must not change the majority. */
internal class ChapterAlignment(
    before: List<Pair<String, ChapterIdentity>>,
    after: List<Pair<String, ChapterIdentity>>,
) {
    val aligned: Boolean
    val sameText: Boolean
    val majority: Boolean

    init {
        fun List<Pair<String, ChapterIdentity>>.index() = filter {
            it.second.number.isFinite() && isRecognizedChapterNumber(it.second.number)
        }.groupBy { chapterNumberKey(it.second.number) }

        val old = before.index()
        val new = after.index()
        val shared = old.keys.intersect(new.keys)
        val names = before.groupBy({
            releaseTitle(it.first.trim().lowercase())
        }, { chapterNumberKey(it.second.number) }).mapValues { it.value.distinct() }
        val shifted = mutableSetOf<String>()
        for ((name, label) in after) {
            val title = releaseTitle(name.trim().lowercase())
            val prior = names[title]?.singleOrNull() ?: continue
            if (title.isNotBlank() && prior != chapterNumberKey(label.number)) shifted += title
        }
        var unchanged = 0
        var conflict = false
        for (key in shared) {
            val left = old.getValue(key)
            val right = new.getValue(key)
            val volumes = left.mapNotNullTo(mutableSetOf()) { it.second.volume }
            val incoming = right.mapNotNullTo(mutableSetOf()) { it.second.volume }
            if (volumes.isNotEmpty() && incoming.isNotEmpty() && volumes != incoming) conflict = true
            val captions = left.mapTo(hashSetOf()) { it.first.trim().lowercase() }
            if (right.any { it.first.isNotBlank() && it.first.trim().lowercase() in captions }) unchanged++
        }
        majority = shared.size >= 2 && shared.size * 2 > old.size &&
            before.count { chapterNumberKey(it.second.number) in shared } > before.size / 2
        aligned = majority && !conflict && shifted.size < 2
        sameText = unchanged >= 2 || (unchanged > 0 && unchanged * 2 >= shared.size)
    }
}
