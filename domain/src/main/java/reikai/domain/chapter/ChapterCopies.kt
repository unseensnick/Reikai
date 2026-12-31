package reikai.domain.chapter

import reikai.util.DisjointSet
import tachiyomi.domain.chapter.service.ChapterRecognition
import kotlin.math.floor

/**
 * Splits [this] into sets of copies of one chapter, every chapter in exactly one set, in the order of
 * each set's first member. Copies share an entry ([ownerOf]) and a recognised number, write that number
 * as the chapter's own, name the same volume when both name one, and come from different scanlators or
 * carry matching titles. A shared number alone is not enough: "Interlude 1" is no copy of "Chapter 1".
 * [markOf] overrides the rule by hand: one that [isApartInSource] matches nothing by it, and one entry's chapters in
 * one [CopyMark.Group] are copies whatever their numbers. The rule is in docs/dev/subsystems/reader.md.
 */
fun <T> List<T>.chapterCopySets(
    numberOf: (T) -> Double,
    nameOf: (T) -> String,
    originOf: (T) -> String?,
    ownerOf: (T) -> Long,
    markOf: (T) -> CopyMark?,
    matchOf: (T) -> ChapterMatch = { ChapterMatch.Empty },
): List<List<T>> {
    val marks = map(markOf)
    val copies = DisjointSet<Int>()
    val byNumber = indices.groupBy { index ->
        val item = this[index]
        ownerOf(item) to (matchOf(item).coverage ?: chapterNumberKey(numberOf(item)))
    }
    val restarted = HashMap<Long, Set<String>>()

    // The numbers a volume can start from are enough to see it restart, once a chapter here names no volume.
    fun restartedIn(owner: Long, bare: ChapterIdentity) = restarted.getOrPut(owner) {
        restartedVolumes(
            listOf(bare) + listOf(0f, 1f).flatMap { byNumber[owner to it].orEmpty() }
                .map { ChapterIdentity(nameOf(this[it]), numberOf(this[it]), matchOf(this[it])) },
        )
    }
    byNumber.values.forEach { numbered ->
        val number = numberOf(this[numbered.first()])
        if (numbered.size == 1) return@forEach
        if (!isRecognizedChapterNumber(number) && matchOf(this[numbered.first()]).coverage == null) return@forEach
        // Plain labels have no title, volume, part or translation metadata to disambiguate.
        // Avoid constructing regexes for every pair on a long, numbered list.
        val first = numbered.first()
        val label = nameOf(this[first])
        if (plainNumber(label, number) && numbered.all {
                val item = this[it]
                numberOf(item) == number && nameOf(item) == label &&
                    matchOf(item) == ChapterMatch.Empty && !marks[it].isApartInSource
            }
        ) {
            for (i in 1 until numbered.size) copies.union(first, numbered[i])
            return@forEach
        }
        // Leave a pathological bucket separate rather than making the input order decide which subset wins.
        if (numbered.size > MAX_VARIANTS) return@forEach
        // Where one chapter could join either of two sets, the names settle it, so every list order agrees.
        val sameNumber = numbered.sortedWith(compareBy({ nameOf(this[it]) }, { originOf(this[it]).orEmpty() }))
        val written = sameNumber.map {
            val chapter = this[it]
            WrittenChapter(nameOf(chapter), numberOf(chapter), originOf(chapter), matchOf(chapter))
        }
        val conflicts = ChapterConflicts()
        written.forEach { conflicts.include(it.identity) }
        val bare = written.firstOrNull { it.identity.volume == null }?.identity
        val apart = if (bare == null || written.all { it.identity.volume == null }) {
            emptySet()
        } else {
            restartedIn(ownerOf(this[numbered.first()]), bare)
        }
        // A chapter joins a set only as a copy of every member, or a bare "Chapter 5" would make one of two parts.
        val sets = mutableListOf<MutableList<Int>>()
        for (at in sameNumber.indices) {
            if (marks[sameNumber[at]].isApartInSource || conflicts.ambiguous(written[at].identity, apart)) continue
            fun joins(other: WrittenChapter) =
                !written[at].identity.isApartFrom(other.identity, apart) && written[at].isCopyOf(other)
            val set = sets.find { set -> set.all { joins(written[it]) } }
            if (set == null) {
                sets += mutableListOf(at)
            } else {
                copies.union(sameNumber[set.first()], sameNumber[at])
                set += at
            }
        }
    }
    indices.filter { marks[it] is CopyMark.Group }
        .groupBy { ownerOf(this[it]) to (marks[it] as CopyMark.Group).key }.values
        .forEach { grouped -> grouped.drop(1).forEach { copies.union(grouped.first(), it) } }
    // Grouping by root in index order keeps each set in list order and the sets in first-member order.
    return indices.groupBy(copies::find).values.map { members -> members.map { this[it] } }
}

const val MAX_VARIANTS = 128

private fun plainNumber(name: String, number: Double): Boolean {
    val digits = name.removePrefix("Chapter ")
    if (digits.isEmpty() || digits.length > 18 || digits.any { it !in '0'..'9' }) return false
    return digits.toLongOrNull()?.toDouble() == number
}

// Prologue and epilogue are left out: sources title real chapters with them.
internal val extraWord = Regex(
    """\b(?:extra|bonus|omake|special|side ?story|notice|announcement|interlude|afterword|hiatus)\b|番外|外传|외전""",
)

fun isExtraChapter(name: String): Boolean = extraWord.containsMatchIn(name.lowercase())

private val nonWord = Regex("""[^\p{L}0-9]+""")

/** "Chapter" as an English name writes it. */
val chapterWords = setOf("ch", "chap", "chapter", "ep", "episode")

// "C" only among chapters already sharing a number: a title may be the word itself ("Plan C").
private val markers = chapterWords + "c"

/** "Chapter" as sources in other languages write it before the number. */
val foreignChapterWords = setOf(
    "глава", "гл", "розділ", "эпизод", "capítulo", "capitulo", "cap", "chapitre", "kapitel", "bölüm", "chương", "bab",
    "rozdział", "capitolo", "hoofdstuk", "episódio", "episodio",
)

/** A chapter number written the East Asian way, the number as its group: "第12章", "12화". */
val eastAsianChapter = Regex("""[第제]?\s*([0-9]+(?:\.[0-9]+)?)\s*[章話话回화장]""")

/** [number] as a name writes it, decimals and a sub-chapter letter included. */
private fun writtenAs(number: Double): Regex {
    val whole = floor(number).toLong()
    return Regex("""(?<![0-9])0*$whole(?:[.,][0-9]+)?(?:\.?[a-z](?![\p{L}]))?(?![0-9])""")
}

/**
 * What [name] counts [number] in when that is not its chapters: "side story" for "Side Story 3", null for
 * "Chapter 3" and for "Ch.70 - Side Story 1", whose 70 is a chapter's. Such a number may be the chapter's all the
 * same ("Extra.68.5" is how some sources write 68.5), so a caller needs more than the label to tell them apart.
 */
fun extraLabel(name: String, number: Double): String? {
    val lower = name.lowercase()
    if (!extraWord.containsMatchIn(lower)) return null
    val text = ChapterRecognition.volume.replace(lower, " ")
    val at = writtenAs(number).find(text) ?: return null
    val counted = text.substring(0, at.range.first).takeLastWhile { !it.isDigit() }
    if (!extraWord.containsMatchIn(counted)) return null
    return counted.split(nonWord).filter { it.isNotEmpty() && it !in markers }.joinToString(" ")
}

/** What a chapter's name says about the number it is stored under, read once per same-numbered set. */
private class WrittenChapter(name: String, number: Double, origin: String?, match: ChapterMatch) {
    val identity = ChapterIdentity(name, number, match)
    private val origin = origin.orEmpty().trim()
    private val numbered: Boolean
    private val words: List<String>

    init {
        val lower = name.lowercase()
        val text = ChapterRecognition.volume.replace(lower, " ")
        val whole = floor(number).toLong()
        val written = writtenAs(number)
        val at = written.find(text)
        numbered = match.corrected || !match.exactNumber.isNullOrBlank() ||
            (at != null && !isRange(text, at, whole) && isChapterPosition(text.substring(0, at.range.first)))
        words = written.replace(text, " ").split(nonWord)
            .filter {
                it.isNotEmpty() && it !in markers && it !in stopWords && !isMarkerTypo(it) &&
                    !foreignWord.matches(it)
            }
    }

    fun isCopyOf(other: WrittenChapter): Boolean {
        if (!identity.compatible(other.identity)) return false
        if (identity.match.coverage != null) return true
        if (!numbered || !other.numbered) return false
        return origin != other.origin || titlesMatch(other)
    }

    // A bare "Chapter 2" matches "Chapter 2: New World"; words one title adds to the other's still match.
    private fun titlesMatch(other: WrittenChapter): Boolean {
        if (words.isEmpty() || other.words.isEmpty()) return true
        return words.toSet().containsAll(other.words) || other.words.toSet().containsAll(words)
    }

    private companion object {
        val stopWords = setOf("the", "a", "an", "of")
        val lastWord = Regex("""(\p{L}+)[\s.]*$""")
        val rangeEnd = Regex("""^-([0-9]+)""")
        val foreignWord =
            Regex("""(?:第|(?<!\p{L})(?:${foreignChapterWords.joinToString("|")})\.?|화|話|话|章)\s*$""")

        // After a chapter word, typos included ("Chaprer 19"), or leading the name.
        fun isChapterPosition(before: String): Boolean =
            ChapterRecognition.chapterPrefix.containsMatchIn(before) ||
                before.none { it.isLetter() } ||
                foreignWord.containsMatchIn(before.trimEnd()) ||
                lastWord.find(before)?.groupValues?.get(1)?.let(::isMarkerTypo) == true

        // "Chapter 16-20" is a span of chapters, which the recognizer reads as 16.2.
        fun isRange(text: String, at: MatchResult, whole: Long): Boolean =
            rangeEnd.find(text.substring(at.range.last + 1))
                ?.groupValues?.get(1)?.toLongOrNull()?.let { it > whole } == true

        fun isMarkerTypo(word: String): Boolean = word.length >= 5 && editDistance(word, "chapter") <= 2
    }
}

/** These new chapters but for the copies, by [chapterCopySets], of one read among the entry's [stored] ones. */
fun <T> List<T>.withoutReadCopies(
    stored: List<T>,
    isRead: (T) -> Boolean,
    numberOf: (T) -> Double,
    nameOf: (T) -> String,
    originOf: (T) -> String?,
    ownerOf: (T) -> Long,
    idOf: (T) -> Long,
    markOf: (T) -> CopyMark?,
    matchOf: (T) -> ChapterMatch = { ChapterMatch.Empty },
): List<T> {
    val readCopies = (stored + this).distinctBy(
        idOf,
    ).chapterCopySets(numberOf, nameOf, originOf, ownerOf, markOf, matchOf)
        .filter { it.any(isRead) }
        .flatMapTo(HashSet()) { copies -> copies.map(idOf) }
    return filterNot { idOf(it) in readCopies }
}

/** The fewest single-character insertions, deletions and substitutions turning [a] into [b]. */
fun editDistance(a: String, b: String): Int {
    val row = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        var diagonal = row[0]
        row[0] = i
        for (j in 1..b.length) {
            val above = row[j]
            row[j] = minOf(row[j] + 1, row[j - 1] + 1, diagonal + if (a[i - 1] == b[j - 1]) 0 else 1)
            diagonal = above
        }
    }
    return row[b.length]
}

/**
 * Each chapter that has copies, with its set's ids by [idOf], one list a set's chapters share: the chapters "Skip
 * duplicate chapters" folds into one, of which the reader stops on one. Built from [chapterCopySets] with the
 * arguments both readers pass it. A chapter outside [visibleIds] can disprove a match but cannot
 * appear in the editor or put a duplicate badge on the only copy the reader can open.
 */
fun <T> List<T>.duplicateCopies(
    numberOf: (T) -> Double,
    nameOf: (T) -> String,
    originOf: (T) -> String?,
    ownerOf: (T) -> Long,
    idOf: (T) -> Long,
    markOf: (T) -> CopyMark?,
    matchOf: (T) -> ChapterMatch = { ChapterMatch.Empty },
    visibleIds: Set<Long>? = null,
): Map<Long, List<Long>> = buildMap {
    for (copies in chapterCopySets(numberOf, nameOf, originOf, ownerOf, markOf, matchOf)) {
        if (copies.size < 2) continue
        val ids = copies.mapNotNull { copy -> idOf(copy).takeIf { visibleIds == null || it in visibleIds } }
        if (ids.size > 1) ids.forEach { put(it, ids) }
    }
}
