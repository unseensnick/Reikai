package reikai.domain.chapter

// Every reader of a chapter name goes through canonicalChapterLabel first, so a shape is understood here once or
// nowhere. What it cannot settle is unsureLabel's, and no read mark, tracker number, copy or move rests on that.

private const val NUMBER = """\d+(?:\.\d+)?"""
private val anyChapterWord = (chapterWords + foreignChapterWords).joinToString("|")
private val labelledChapter =
    Regex("""(?<!\p{L})(?:$anyChapterWord)[ .:]*#?\s*\d|[第제]?\s*$NUMBER\s*[章話话回화장]""", RegexOption.IGNORE_CASE)

private val thousands = Regex("""(?<![\d.,])\d{1,3}(?:,\d{3})+(?![\d.,])""")
private val pluralWord = Regex("""^(?:chapters|episodes|chs|eps)\b(?=[ .]*\d)""", RegexOption.IGNORE_CASE)
private val foreignVolume = Regex(
    """^(?:(?:tome|tomo|band|bd|том|volumen)\.?\s*($NUMBER)|[第제]?\s*($NUMBER)\s*[巻卷권])[\s.,:-]*""" +
        """(?=(?:$anyChapterWord)\.?\s*\d|[第제]?\s*$NUMBER\s*[章話话回화장])""",
    RegexOption.IGNORE_CASE,
)

// The episode is local to the season. Only an explicit chapter in parentheses supplies the series number.
private val episodeWithChapter = Regex(
    """^(?:[\[(]\s*(?:s|season)\s*(\d+)\s*[\])]\s*)?(?:ep(?:isode)?\.?\s*#?$NUMBER|(?=special episode))""" +
        """\s*(?:[-:]\s+)?(.*?)\s*\((ch(?:ap(?:ter)?)?\.?\s*#?$NUMBER[a-z]?)\)$""",
    RegexOption.IGNORE_CASE,
)

// An arc's own chapter count in front of the episode: "第3章 Arc - 第1話 Title" is episode 1.
private val arcHeading = Regex("""^.*章.*\s-\s+(?=[第제]?\s*\d+\s*[話话回화])""")

// "1858: 4th of July" is chapter 1858. A local volume folder leads only a bare or labelled number.
private val numericTitle =
    Regex("""^($NUMBER)(?:\s*:\s+(?=\d)|\s+-\s+(?=\d+[^\s\d.-]|\d+\s+\p{L}))(?!$NUMBER\s*[章話话回화장])""")
private val version = Regex("""(\d)\s*v\d+$""", RegexOption.IGNORE_CASE)
private val volumeExtras = Regex("""(\d\s*[-:]\s*)vol(?:ume)?\.?\s*\d+\s+extras?$""", RegexOption.IGNORE_CASE)
private val bracketedExtra = Regex("""(\d)\s*[(\[](extra|bonus|omake|special)[)\]]$""", RegexOption.IGNORE_CASE)
private val bracketedYear = Regex("""\(((?:19|20)\d{2})\)""")

/** [name] with the shapes other languages and sites use rewritten as "vol. 2 chapter 5: Title". */
fun canonicalChapterLabel(name: String): String {
    var label = name
    if (label.any { it in '０'..'９' }) {
        val plain = label.map { if (it in '０'..'９') '0' + (it - '０') else it }.joinToString("")
        // Outside a label such digits are title text, as in the halves "番外編１上" and "番外編１下".
        if (labelledChapter.containsMatchIn(plain)) label = plain
    }
    if (label.none(Char::isDigit) || plainChapterNumber(label) != null) return label
    label = thousands.replace(label) { it.value.replace(",", "") }
    label = pluralWord.replaceFirst(label, "chapter")
    label = foreignVolume.replace(label) { "vol. ${it.groupValues[1].ifEmpty { it.groupValues[2] }} " }
    if (label.endsWith(')')) {
        episodeWithChapter.matchEntire(label)?.let {
            val (season, title, chapter) = it.destructured
            label = (if (season.isEmpty()) "" else "s$season ") + chapter +
                (if (title.isEmpty() || title.startsWith('+')) "" else ": $title")
        }
    }
    label = arcHeading.replaceFirst(label, "")
    label = numericTitle.replaceFirst(label, "chapter $1: ")
    if (labelledChapter.containsMatchIn(label)) label = version.replaceFirst(label, "$1")
    label = volumeExtras.replaceFirst(label, "$1extra")
    label = bracketedExtra.replaceFirst(label, "$1: $2")
    return bracketedYear.replace(label, "$1")
}

private val arcEpisode = Regex("""(?:^|\s-\s+)\d+(?:-\d+)*-(?:\d+|\p{L}+\d*)\s*[.．:：]\s*\S""")
private val kanjiArc = Regex("""^第?[一二三四五六七八九十百]+章.*[\d０-９]""")
private val letteredNumber = Regex(
    """^(?:(?:\d+\.\d+\s+[a-z]{1,4}|\d+\s+[a-z]{1,2})(?:\s*\(.*\))?|""" +
        """\d+\.[a-z](?:\s.*)?|[abd-rtuw-z]\.\d+)$""",
)
private val anyNumber = Regex("""(?<![\d.])$NUMBER""")

/**
 * Whether [label], canonical and lower-case, holds a number that may not be its chapter's: "1-2.Dream" counts within
 * an arc, "1.00 C" is another chapter than "1.00", and "Kaiju No. 8 13" does not say which of its numbers counts.
 */
internal fun unsureLabel(label: String): Boolean = when {
    arcEpisode.containsMatchIn(label) || letteredNumber.matches(label) -> true
    labelledChapter.containsMatchIn(label) -> false
    kanjiArc.containsMatchIn(label) -> true
    volumeNumberIn(label) != null -> false
    !label.first().isLetter() || label.startsWith("part") || label.any { it in "#:([-–—" } -> false
    else -> anyNumber.findAll(label).count() > 1
}

private val spacedSpan = Regex("""\d\s+[-–~]\s+\d""")

/** Whether the range in [name] may be a title instead: "Chapter 7 - 11" can be chapter 7, titled "11". */
internal fun isLooseSpan(name: String): Boolean = spacedSpan.containsMatchIn(name)
