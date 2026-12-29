package reikai.domain.chapter

/** Compare distinct chapter numbers. Uploading another translation must not change the majority. */
internal class ChapterAlignment(
    before: List<Pair<String, ChapterIdentity>>,
    after: List<Pair<String, ChapterIdentity>>,
) {
    val contradicted: Boolean
    val aligned: Boolean
    val sameText: Boolean

    init {
        fun List<Pair<String, ChapterIdentity>>.index() = filter {
            it.second.number.isFinite() && isRecognizedChapterNumber(it.second.number)
        }.groupBy { chapterNumberKey(it.second.number) }

        val old = before.index()
        val new = after.index()
        val shared = old.keys.intersect(new.keys)
        val names = before.groupBy({
            releaseTitle(it.first.trim().lowercase())
        }, { chapterNumberKey(it.second.number) })
        val shifted = after.any { (name, label) ->
            val title = releaseTitle(name.trim().lowercase())
            val numbers = names[title]
            title.isNotBlank() && numbers?.size == 1 && numbers.single() != chapterNumberKey(label.number)
        }
        var unchanged = false
        val conflict = shared.any { key ->
            val left = old.getValue(key)
            val right = new.getValue(key)
            val volumes = (left + right).mapNotNullTo(mutableSetOf()) { it.second.volume }
            val captions = left.mapTo(hashSetOf()) { it.first.trim().lowercase() }
            if (right.any { it.first.isNotBlank() && it.first.trim().lowercase() in captions }) unchanged = true
            volumes.size > 1
        }
        contradicted = shifted || conflict
        aligned = !contradicted && shared.size >= 2 && shared.size * 2 > old.size &&
            before.count { chapterNumberKey(it.second.number) in shared } > before.size / 2
        sameText = unchanged
    }
}
