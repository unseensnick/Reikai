package reikai.domain.novel

import reikai.domain.chapter.editDistance

/**
 * Whether two chapter names carry one title that a site spelled, cut or annotated differently. Close titles of
 * different chapters pass too ("The Guard" and "The Guards"), so it is only asked of two chapters the rest of the
 * list already puts at one place, and is never a key of its own (docs/dev/subsystems/merged-series.md).
 */
internal object NovelTitleSpelling {

    fun isOneTitle(a: String, b: String): Boolean {
        val left = title(a)
        val right = title(b)
        if (left.isEmpty() || right.isEmpty()) return false
        if (closedUp(left) == closedUp(right) || isMisspelled(left.split(' '), right.split(' '))) return true
        val leftBare = withoutNote(a)
        val rightBare = withoutNote(b)
        // Two notes that differ may be what tells the chapters apart.
        if ((leftBare == null) == (rightBare == null)) return false
        return closedUp(title(leftBare ?: a)) == closedUp(title(rightBare ?: b))
    }

    private fun title(name: String): String =
        NovelChapterAggregation.normalizedTitle(withCapitalI(withLatinLetters(NovelChapterAggregation.elide(name))))

    /** One word differs, by one letter or two swapped ones, and neither says which chapter of several this is. */
    private fun isMisspelled(a: List<String>, b: List<String>): Boolean {
        if (a.size != b.size) return false
        val at = a.indices.singleOrNull { a[it] != b[it] } ?: return false
        val (short, long) = listOf(a[at], b[at]).sortedBy { it.length }
        if (tellsApart(short) || tellsApart(long)) return false
        // Some sites cut the last letter of a title, however short its last word is.
        if (at == a.lastIndex && short.length > 1 && long.dropLast(1) == short) return true
        return when {
            short.length < SHORTEST_MISSPELLED -> false
            isSwapped(short, long) -> true
            // "Night" and "Light" are two words, not one misspelled.
            short.length == long.length && short.length < SHORTEST_REPLACED -> false
            else -> editDistance(short, long) == 1
        }
    }

    private const val SHORTEST_MISSPELLED = 5
    private const val SHORTEST_REPLACED = 7

    private fun isSwapped(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        val at = a.indices.firstOrNull { a[it] != b[it] } ?: return false
        return at < a.lastIndex && a[at] == b[at + 1] && a[at + 1] == b[at] && a.drop(at + 2) == b.drop(at + 2)
    }

    private val romanNumeral = Regex("""[ivx]+""")
    private val orderWords = (
        "one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen " +
            "eighteen nineteen twenty thirty forty fifty sixty seventy eighty ninety hundred thousand million " +
            "first second third fourth fifth sixth seventh eighth ninth tenth eleventh twelfth " +
            "half start begin beginning middle end ending final last previous next upper lower before after " +
            "early late old new"
        ).split(' ').toSet()

    /** A word one title of a series differs from the next by. */
    private fun tellsApart(word: String) =
        word.any { it.isDigit() } || word in orderWords || romanNumeral.matches(word)

    private val partWords = setOf("part", "pt", "vol", "volume", "book", "extra", "bonus", "side", "special")
    private val word = Regex("""[\p{L}\p{N}]+""")
    private val note = Regex("""\s*[(\[]([^()\[\]]*\p{L}[^()\[\]]*)[)\]]\s*$""")

    /** [name] without the bracketed note it ends in ("(Edited!)"), or null when it has none or one that says which part. */
    private fun withoutNote(name: String): String? {
        val found = note.find(name) ?: return null
        val says = word.findAll(found.groupValues[1].lowercase()).map { it.value }
        return if (says.any { tellsApart(it) || it in partWords }) null else name.substring(0, found.range.first)
    }

    // Two numbers stay two: "Level 1 1" is not "Level 11".
    private val spaceInWords = Regex("""(?<![0-9]) | (?![0-9])""")

    private fun closedUp(title: String) = title.replace(spaceInWords, "")

    // By shape, so case matters: the Cyrillic capital "В" looks like B and the small "в" like nothing.
    private val latinDouble = (
        "АВЕЅІЈКМНОРСТХУҮԚԜ".zip("ABESIJKMHOPCTXYYQW") + "аеѕіјорсухԁһԛԝӏ".zip("aesijopcyxdhqwl") +
            "ΑΒΕΖΗΙΚΜΝΟΡΤΥΧ".zip("ABEZHIKMNOPTYX") + "ονι".zip("ovi")
        ).toMap()
    private val cyrillicOrGreek = Regex("""[\p{IsCyrillic}\p{IsGreek}]""")
    private val latin = Regex("""\p{IsLatin}""")

    /** Cyrillic and Greek letters some sites put into English words, back in Latin. A title in Russian or Greek holds
     *  letters with no Latin double, and keeps every letter. */
    private fun withLatinLetters(name: String): String {
        val foreign = cyrillicOrGreek.findAll(name).map { it.value.single() }
        if (!latin.containsMatchIn(name) || foreign.any { it !in latinDouble }) return name
        return name.map { latinDouble[it] ?: it }.joinToString("")
    }

    private val romanWithL = Regex("""[lLI]{1,3}|[lL][VX]|[VX]+[lLI]{1,3}""")
    private val lBeforeConsonant = Regex("""^(?:l(?=[bcdfgkmnprstwxz])|L(?=n$|[bcdfgkmnprstwxz]\p{L}{2}))""")
    private val capitalIInWord = Regex("""(?<=[a-z])(?<!Mc|Mac)I""")

    /** An l where no word has one, as the capital I it was copied from ("lsland", "World War ll"), and the reverse
     *  inside a word. "Fail" and "Fall" are both words, so nothing decides between them. */
    private fun withCapitalI(name: String): String = word.replace(name) { match ->
        val token = match.value
        if (romanWithL.matches(token)) {
            token.replace('l', 'I').replace('L', 'I')
        } else {
            token.replace(lBeforeConsonant, "I").replace(capitalIInWord, "l")
        }
    }
}
