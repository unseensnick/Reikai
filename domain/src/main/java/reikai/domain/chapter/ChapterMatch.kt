package reikai.domain.chapter

import tachiyomi.domain.chapter.service.ChapterRecognition
import java.io.Serializable
import java.util.Collections
import java.util.IdentityHashMap

/** Accept additional subtitle text only when both labels identify the same chapter.
 * A shared list index alone cannot connect two entirely different titles. */
fun compatibleReleaseNames(previous: String, next: String, corrected: Boolean): Boolean {
    if (previous.length > 1024 || next.length > 1024) return previous == next
    val old = previous.trim().lowercase()
    val new = next.trim().lowercase()
    if (old.isBlank() || new.isBlank()) return false
    if (old == new) return true
    val a = WrittenLabel(old)
    val b = WrittenLabel(new)
    if (a.extra != b.extra) return false
    if (a.shape != b.shape && !((a.inTitle && b.shape == null) || (b.inTitle && a.shape == null))) return false
    if (a.volume != null && b.volume != null && a.volume != b.volume) return false
    val first = a.number ?: return false
    val second = b.number ?: return false
    if (first != second && (!corrected || first.last().isLetter() || second.last().isLetter())) return false
    val left = releaseTitle(old)
    val right = releaseTitle(new)
    return left.isEmpty() || right.isEmpty() || left == right
}

// Strip only the leading label. A volume or chapter mentioned in the subtitle can distinguish two releases.
fun releaseTitle(name: String): String {
    if (name.length > 1024) return name
    val label = canonicalChapterLabel(name)
    val volume = ChapterRecognition.volume.matchAt(label, 0)
    val chapter = if (volume != null) label.substring(volume.range.last + 1).trim() else label
    if (plainChapterNumber(chapter) != null || chapter.toDoubleOrNull() != null) return ""
    return (numberedTitle.matchEntire(chapter)?.groupValues?.get(2) ?: chapter)
        .replace('’', '\'').replace('‘', '\'').trimEnd('.', '!', '?', '。', '！', '？')
        .let { title ->
            // A source adds a lock or a star to a title it already lists. A title of symbols alone keeps them.
            if (title.lastOrNull()?.isLetterOrDigit() != false) return title
            symbolEnd.replace(title, "").ifEmpty { title }
        }
}

private val symbolEnd = Regex("""[\p{So}\uFE0F\s.!?。！？]+$""")

/** Facts that a numeric sort key cannot represent. Empty exact number means explicitly unnumbered. */
data class ChapterMatch(
    val exactNumber: String? = null,
    val volume: String? = null,
    val language: String? = null,
    val coverage: String? = null,
    val explicitUnread: Boolean = false,
    val corrected: Boolean = false,
) : Serializable {
    companion object {
        val Empty = ChapterMatch()
    }
}

// A bare number leading a name whose chapter number comes after it, as a local volume folder "01" leads
// "01 - Ch 001" or "01 - 001": that number is the volume, so chapters numbered again in each volume stay
// apart. Require a separator because sources also repeat their number as in "5 Chapter 5".
private val leadingNumber = Regex("""^\s*([0-9]+(?:\.[0-9]+)?)\s*[-:._]\s+""")
private val chapterNumberAfter = Regex("""^[0-9]|\b(?:ch|chap|chapter|ep|episode)\.?\s*#?[0-9]""")

private fun leadingVolume(name: String): Double? = leadingNumber.find(name)
    ?.takeIf { chapterNumberAfter.containsMatchIn(name.substring(it.range.last + 1)) }
    ?.groupValues?.get(1)?.toDoubleOrNull()

private val partLabel =
    Regex("""\b(?:part|pt)\.?\s*(\d+|[ivx]+)(?:\s*(?:of|/)\s*(\d+))?\b|\((\d+)(?:\s*/\s*(\d+))?\)""")
private val rangeLabel = Regex("""(\d+)\s*[-–~]\s*(\d+)\b""")

// A subtitle can describe an ordinary day as special or start with a number of years.
private val numberedTitle = Regex(
    """^(?:(?:ch|chap|chapter|ep|episode)\.?\s*#?\s*)?(\d+(?:\.\d+)?[a-z]?)(?:(?:\s*[:：]\s*|\s+-\s+|\s+)(.+))?$""",
)
private val ordinaryTitle = Regex("""(?:special|bonus|extra)\s+\p{L}.*""")
private val extraContent = Regex(
    """(?:special|bonus|extra)\s[\p{L}\s]*\b""" +
        """(?:art|chapters?|episodes?|illustrations?|pages?|(?:side ?)?stor(?:y|ies))\b""",
)
private val numericSubtitle = Regex("""^\d+(?:%.*|/\d.*|\s+\p{L}.*)""")

fun startsNumericSubtitle(title: String) = numericSubtitle.matches(title)

private val fractionalExtra = Regex("""extra\.\d+\.\d+""")
private val namedSideStory = Regex("""(?:ch|chapter)\.?\s*\d+\s*-\s*side story \d+""")
private val decimal = Regex("""[0-9]+(?:\.[0-9]+)?""")

// A site counting 14.9, 14.10 means the zero, so only an empty fraction is dropped.
private val countedDecimal = Regex("""0*([0-9]+\.[0-9]*[1-9]0+)""")

private fun String.normalizedNumber(): String = when {
    length > 48 || !decimal.matches(this) -> this
    else -> countedDecimal.matchEntire(this)?.groupValues?.get(1)
        ?: toBigDecimal().stripTrailingZeros().toPlainString()
}

// Only an explicit chapter word and a whole number. Bare numbers, volumes, parts and
// suffixes need the full readers, which interpret those cases differently.
private val numberedLabel = Regex("""(?:${chapterWords.joinToString("|")})[ .:]+([0-9]+)[ .!?:]*""")

fun plainChapterNumber(name: String): Double? =
    numberedLabel.matchEntire(name.lowercase())?.groupValues?.get(1)?.toDouble()

/** Read the source's label before applying corrections or inferred numbers. Refresh and copy matching
 * must agree on which parts and ranges the name distinguishes. */
class WrittenLabel(name: String) {
    val volume: Double?
    val number: String?
    val extra: Boolean
    val shape: String?

    /** The name holds a number that may not be its chapter's, so [number] is left out. */
    val unsure: Boolean
    internal val inTitle: Boolean
    internal val subtitlePart: Boolean
    internal val standaloneMarker: Boolean

    init {
        // Bound backtracking in part and range searches without treating a truncated number as fact.
        val lower = if (name.length <= 1024) canonicalChapterLabel(name.trim().lowercase()) else ""
        val plain = plainChapterNumber(lower)
        if (plain != null) {
            volume = null
            number = plain.toString()
            extra = false
            shape = null
            unsure = false
            inTitle = false
            subtitlePart = false
            standaloneMarker = false
        } else {
            val namedVolume = volumeNumberIn(lower)
            volume = namedVolume ?: leadingVolume(lower)
            // A local folder can prefix a bare chapter file, as in "Vol. 1 - 004".
            // Its separator is not the start of a range, but the file itself can be one.
            val chapter = when {
                namedVolume != null || ChapterRecognition.volume.containsMatchIn(lower) ->
                    ChapterRecognition.volume.replace(lower, " ")
                volume != null -> leadingNumber.replaceFirst(lower, "")
                else -> lower
            }
            val part = partLabel.find(chapter)
            val subtitle = numberedTitle.matchEntire(chapter.trim())?.groups?.get(2)?.value
            // "The Fight Part 2" can be a title at a stable address. A bare "Part 2"
            // or an explicit total still identifies an installment.
            inTitle = part != null && subtitle != null && part.groupValues[2].isEmpty() &&
                part.groupValues[4].isEmpty() &&
                subtitle.removeSuffix(")").endsWith(part.value.removeSuffix(")")) &&
                subtitle.substringBeforeLast(part.value).any(Char::isLetter)
            subtitlePart = inTitle && part != null && part.groupValues[3].isNotEmpty()
            // A lone marker can be a title, but it supplies no evidence for moving or skipping a release.
            val marker = subtitle ?: chapter.trim()
            standaloneMarker = inTitle || marker == "bonus" || marker == "extra" ||
                (
                    part != null && marker == part.value && part.groupValues[3].isNotEmpty() &&
                        part.groupValues[4].isEmpty()
                    )
            val numberedProse = subtitle != null && startsNumericSubtitle(subtitle)
            val label = if (numberedProse) chapter.substringBefore(" - ") else chapter
            unsure = lower.isNotEmpty() && unsureLabel(lower)
            val written = ChapterRecognition.writtenNumber(if (part == null) label else partLabel.replace(label, " "))
            shape = if (part != null) {
                val (_, index, count, bracket, bound) = part.groupValues
                "part:" + index.ifEmpty { bracket } + ":" + count.ifEmpty { bound }
            } else {
                // An inferred numeric prefix alone cannot prove that "45 - 46" starts with a volume.
                val rangeSource = if (namedVolume == null) lower else chapter
                // A score or date after prose belongs to the title, even if it starts at the chapter number.
                rangeLabel.find(rangeSource)?.takeUnless {
                    unsure || numberedProse || (
                        subtitle != null && it.value in subtitle &&
                            subtitle.substringBefore(it.value).any(Char::isLetter)
                        )
                }?.let { span ->
                    val (start, end) = span.destructured
                    if ((end.toLongOrNull() ?: 0) > (start.toLongOrNull() ?: Long.MAX_VALUE)) {
                        "range:$start:$end"
                    } else {
                        null
                    }
                }
            }
            number = when {
                unsure -> null
                shape?.startsWith("range:") == true -> shape.split(':')[1]
                else -> written?.let { read ->
                    countedDecimal.findAll(label).firstOrNull { it.value.toDouble() == read.toDoubleOrNull() }?.value
                        ?: read
                }
            }
            // Some sources write ordinary fractional numbers as Extra.68.5 or mention a
            // side story after an explicit chapter label.
            extra = when {
                !isExtraChapter(lower) || fractionalExtra.matches(lower) || namedSideStory.matches(lower) -> false
                subtitle == null -> true
                !extraWord.matchesAt(subtitle, 0) -> false
                else -> !ordinaryTitle.matches(subtitle) || extraContent.matchesAt(subtitle, 0)
            }
        }
    }
}

/** Constraints are resolved before selecting a visible copy. An unknown must never bridge two known values. */
class ChapterIdentity(name: String, val number: Double, val match: ChapterMatch) {
    val volume: String?
    val language = ChapterLanguage(match.language).code
    val extra: Boolean
    val exact: String?
    internal val shape: String?
    val partial get() = shape != null
    val standaloneTitle: Boolean
    val unsure: Boolean
    internal val subtitlePart: Boolean
    private val suffix: Char?
    private val unnumberedTitle: String?

    init {
        val label = WrittenLabel(name)
        volume = (
            match.volume?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let {
                volumeNumberIn(it)?.toString() ?: it
            } ?: label.volume?.toString()
            )?.normalizedNumber()
        extra = label.extra && !match.corrected
        shape = match.coverage ?: label.shape
        subtitlePart = match.coverage == null && label.subtitlePart
        standaloneTitle = subtitlePart || (match.coverage == null && label.standaloneMarker)
        unsure = label.unsure && !match.corrected && match.exactNumber == null
        val written = label.number
        val source = when {
            match.exactNumber == "" -> ""
            // An older backup may have kept only the numeric prefix.
            written?.lastOrNull()?.isLetter() == true -> written
            match.exactNumber != null -> match.exactNumber.trim().lowercase()
            else -> written
        }
        suffix = source?.lastOrNull()?.takeIf { it.isLetter() }
        // A correction replaces the number, not an explicit distinction between releases.
        exact = if (match.corrected) {
            if (suffix == null) number.toString().normalizedNumber() else "$number$suffix"
        } else {
            source?.normalizedNumber()
        }
        unnumberedTitle = if (exact == null) name.trim().lowercase() else null
    }

    fun compatible(
        other: ChapterIdentity,
        titleAnchor: Boolean = false,
        allowSubtitlePart: Boolean = false,
    ): Boolean {
        if (extra != other.extra) return false
        if (shape != other.shape &&
            !(allowSubtitlePart && ((subtitlePart && !other.partial) || (other.subtitlePart && !partial)))
        ) {
            return false
        }
        if (volume != null && other.volume != null && volume != other.volume) return false
        if (language != null && other.language != null && language != other.language) return false
        if (match.coverage != null && match.coverage == other.match.coverage) return true
        if (suffix != other.suffix) return false
        if (exact == "" || other.exact == "") return titleAnchor && exact == other.exact
        if (unsure || other.unsure) return unnumberedTitle == other.unnumberedTitle
        // Two unrelated titles can occupy the same inferred slot between numbered chapters.
        if (exact == null && other.exact == null) return titleAnchor || unnumberedTitle == other.unnumberedTitle
        if (exact == other.exact) return true
        if (suffix != null) return false
        // A legacy extension may have widened a Float even in the displayed name. Only accept
        // the two actual round-trip spellings. Explicit source labels always keep their precision.
        if (match.exactNumber == null && other.match.exactNumber == null &&
            number.toFloat() == other.number.toFloat() && exact == number.toString().normalizedNumber() &&
            other.exact == other.number.toString().normalizedNumber() &&
            (number == number.toFloat().toDouble() || other.number == other.number.toFloat().toDouble())
        ) {
            return true
        }
        if (titleAnchor && !match.corrected && !other.match.corrected &&
            match.exactNumber == null && other.match.exactNumber == null
        ) {
            return true
        }
        if (exact == null || other.exact == null) return chapterNumberKey(number) == chapterNumberKey(other.number)
        return false
    }
}

/**
 * The volumes and seasons in one list that count from 1 again beside chapters naming none, as "[S2] Episode 1" beside
 * "Episode 1". A chapter naming no volume is in none of these. One shared number alone can be the same chapter posted
 * twice, "Ch. 4" and "Vol. 2 Ch. 4", so it proves nothing.
 */
fun restartedVolumes(list: Iterable<ChapterIdentity>): Set<String> {
    var bare = false
    val restarted = hashSetOf<String>()
    for (label in list) {
        val volume = label.volume
        if (!isRecognizedChapterNumber(label.number)) continue
        if (volume == null) {
            bare = true
        } else if (label.number <= 1 && !label.extra && (volume.toDoubleOrNull() ?: 0.0) > 1) {
            restarted += volume
        }
    }
    return if (bare) restarted else emptySet()
}

/** Whether one of the two names a volume the other cannot be in, by [restartedVolumes]. */
fun ChapterIdentity.isApartFrom(other: ChapterIdentity, restarted: Set<String>): Boolean = restarted.isNotEmpty() &&
    ((volume == null && other.volume in restarted) || (other.volume == null && volume in restarted))

/** One pass over the whole candidate bucket, including unavailable-to-the-reader copies such as hidden groups. */
class ChapterConflicts {
    private var volume: String? = null
    private val volumes = HashSet<String>(2)
    private var language: String? = null
    var multipleVolumes = false
        private set
    private var multipleLanguages = false

    internal var releases = 0
        private set

    fun include(label: ChapterIdentity) {
        releases++
        label.volume?.let {
            if (volume != null && volume != it) multipleVolumes = true
            volume = it
            volumes += it
        }
        label.language?.let {
            if (language != null && language != it) multipleLanguages = true
            language = it
        }
    }

    /** A chapter naming no volume could be in any listed one, unless all of them are [restarted] and so none is its. */
    fun ambiguous(label: ChapterIdentity, restarted: Set<String> = emptySet()): Boolean =
        (multipleVolumes && label.volume == null && !restarted.containsAll(volumes)) ||
            (multipleLanguages && label.language == null)
}

/** Resolve unknowns against the complete source lists before the walk chooses a representative. */
class ChapterCandidates<T>(
    chapters: List<T>,
    number: (T) -> Double,
    name: (T) -> String,
    match: (T) -> ChapterMatch,
    key: (T) -> Any? = { null },
    source: (T) -> Long? = { null },
) {
    private val standaloneSubtitles = HashMap<Float, String?>()
    private val labels = IdentityHashMap<T, ChapterIdentity>(chapters.size)
    private val ambiguous = Collections.newSetFromMap(IdentityHashMap<T, Boolean>())
    private val ambiguousNumber = Collections.newSetFromMap(IdentityHashMap<T, Boolean>())
    private val restarted: Set<String>

    init {
        val needed = if (chapters.size > MAX_VARIANTS) rejectOversized(chapters, number, key) else emptySet()
        // Sources often use identical labels. Keep only the last interpretation of a name
        // during this pass. Every release still contributes to the conflict checks.
        val parsed = HashMap<String, ChapterIdentity>()
        val buckets = mutableMapOf<Any, ChapterConflicts>()
        for (chapter in chapters) {
            val value = number(chapter)
            // A rejected title can still supply volume or language evidence to a different title
            // sharing its number. Only skip parsing if no remaining candidate needs that evidence.
            if (chapter in ambiguous && chapterNumberKey(value) !in needed) continue
            // ChapterIdentity reads the lower-case form throughout. Title spelling and
            // case-sensitive novel annotations are handled separately from this index.
            val text = name(chapter).lowercase()
            val facts = match(chapter)
            val identity = parsed[text]?.takeIf { it.number.toBits() == value.toBits() && it.match == facts }
                ?: ChapterIdentity(text, value, facts).also { parsed[text] = it }
            labels[chapter] = identity
            if (isRecognizedChapterNumber(identity.number)) {
                val numeric = identity.slot
                if (identity.subtitlePart) standaloneSubtitles[numeric] = identity.shape
                buckets.getOrPut(numeric, ::ChapterConflicts).include(identity)
            }
            key(chapter)?.let { buckets.getOrPut(it, ::ChapterConflicts).include(identity) }
        }
        restarted = if (labels.values.none { it.volume != null }) {
            emptySet()
        } else {
            chapters.groupBy(source).values.flatMapTo(hashSetOf()) { restartedVolumes(it.mapNotNull(labels::get)) }
        }
        // One source repeating the number, or two sources naming different parts, rules out a bare match.
        val origins = HashMap<Float, MutableSet<Long>>()
        for (chapter in chapters) {
            val identity = labels[chapter] ?: continue
            val numeric = identity.slot
            if (standaloneSubtitles.isNotEmpty() && numeric in standaloneSubtitles) {
                val owner = source(chapter)
                val repeated = owner != null && !origins.getOrPut(numeric, ::HashSet).add(owner)
                if (repeated || (identity.partial && identity.shape != standaloneSubtitles[numeric])) {
                    standaloneSubtitles.remove(numeric)
                }
            }
            if (chapter in ambiguous) continue
            if (buckets[numeric]?.ambiguous(identity, restarted) == true) {
                // A bare "Chapter 5" has no title to be matched by instead.
                val titled = releaseTitle(name(chapter).lowercase()).isNotBlank()
                (if (titled) ambiguousNumber else ambiguous).add(chapter)
            }
            if (key(chapter)?.let { buckets[it]?.ambiguous(identity, restarted) } == true) ambiguous.add(chapter)
        }
    }

    private fun rejectOversized(chapters: List<T>, number: (T) -> Double, key: (T) -> Any?): Set<Float> {
        val sizes = HashMap<Any, Int>()
        var oversized = false
        fun count(value: Any) {
            val size = (sizes[value] ?: 0) + 1
            sizes[value] = size
            if (size > MAX_VARIANTS) oversized = true
        }
        for (chapter in chapters) {
            val value = number(chapter)
            if (isRecognizedChapterNumber(value)) count(chapterNumberKey(value))
            key(chapter)?.let(::count)
        }
        if (!oversized) return emptySet()

        val needed = HashSet<Float>()
        for (chapter in chapters) {
            val numeric = chapterNumberKey(number(chapter))
            if ((sizes[key(chapter) ?: numeric] ?: 0) > MAX_VARIANTS) {
                ambiguous.add(chapter)
            } else {
                needed.add(numeric)
            }
        }
        return needed
    }

    private val ChapterIdentity.slot get() = chapterNumberKey(trackingValue())

    /** The number [item] is matched by: a "Part 2" in its title is not a fraction of it. */
    fun numberOf(item: T): Double? = labels[item]?.trackingValue()

    /** Whether [item] can be matched at all. A [title] stands whatever volumes share the number. */
    fun eligible(item: T, title: Boolean = false): Boolean =
        item !in ambiguous && (title || item !in ambiguousNumber)

    fun compatible(first: T, second: T, title: Boolean): Boolean {
        if (!eligible(first, title) || !eligible(second, title)) return false
        val a = labels.getValue(first)
        val b = labels.getValue(second)
        if (!title && a.isApartFrom(b, restarted)) return false
        val allowSubtitle = standaloneSubtitles.isNotEmpty() && a.slot == b.slot && a.slot in standaloneSubtitles
        return a.compatible(b, title, allowSubtitle)
    }
}
