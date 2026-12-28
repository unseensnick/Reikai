package reikai.domain.chapter

import tachiyomi.domain.chapter.service.ChapterRecognition
import java.io.Serializable
import java.util.Collections
import java.util.IdentityHashMap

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
private val fractionalExtra = Regex("""extra\.\d+\.\d+""")
private val namedSideStory = Regex("""(?:ch|chapter)\.?\s*\d+\s*-\s*side story \d+""")
private val decimal = Regex("""[0-9]+(?:\.[0-9]+)?""")

private fun String.normalizedNumber(): String =
    if (length <= 48 && decimal.matches(this)) toBigDecimal().stripTrailingZeros().toPlainString() else this

// Only an explicit chapter word and a whole number. Bare numbers, volumes, parts and
// suffixes need the full readers, which interpret those cases differently.
private val numberedLabel = Regex("""(?:${chapterWords.joinToString("|")})[ .:]+([0-9]+)[ .!?:]*""")

fun plainChapterNumber(name: String): Double? =
    numberedLabel.matchEntire(name.lowercase())?.groupValues?.get(1)?.toDouble()

/** Constraints are resolved before selecting a visible copy. An unknown must never bridge two known values. */
class ChapterIdentity(name: String, val number: Double, val match: ChapterMatch) {
    private val lower = name.lowercase()
    private val plain = plainChapterNumber(lower)
    val volume = match.volume?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()?.let {
        volumeNumberIn(it)?.toString() ?: it
    }?.normalizedNumber() ?: if (plain == null) {
        (volumeNumberIn(lower) ?: leadingVolume(lower))?.toString()?.normalizedNumber()
    } else {
        null
    }
    val language = match.language?.trim()?.lowercase()?.replace('_', '-')?.takeIf { it.isNotEmpty() }

    // Some sources write ordinary fractional numbers as Extra.68.5. A side story mentioned
    // after an explicit chapter label also need not be the work that the source counted.
    val extra =
        plain == null && isExtraChapter(lower) && !fractionalExtra.matches(lower) && !namedSideStory.matches(lower)
    private val written = when {
        match.corrected -> null
        plain != null -> plain.toString()
        else -> ChapterRecognition.writtenNumber(partLabel.replace(lower, " "))
    }
    val exact = when {
        match.corrected -> number.toString()
        match.exactNumber == "" -> ""
        // An older backup may have kept only the numeric prefix. Do not discard stronger
        // evidence still present in the name, even when the stored sort key looks exact.
        written?.lastOrNull()?.isLetter() == true -> written
        match.exactNumber != null -> match.exactNumber.trim().lowercase()
        else -> written
    }?.normalizedNumber()
    private val shape = match.coverage ?: if (plain != null || !lower.any(Char::isDigit)) {
        null
    } else {
        partLabel.find(lower)?.let { part ->
            val (_, index, count, bracket, bound) = part.groupValues
            "part:" + index.ifEmpty { bracket } + ":" + count.ifEmpty { bound }
        } ?: rangeLabel.find(lower)?.let { span ->
            val (start, end) = span.destructured
            if ((end.toLongOrNull() ?: 0) > (start.toLongOrNull() ?: Long.MAX_VALUE)) "range:$start:$end" else null
        }
    }
    val partial get() = shape != null
    private val suffix = exact?.lastOrNull()?.takeIf { it.isLetter() }

    fun compatible(other: ChapterIdentity, titleAnchor: Boolean = false): Boolean {
        if (shape != other.shape || extra != other.extra) return false
        if (volume != null && other.volume != null && volume != other.volume) return false
        if (language != null && other.language != null && language != other.language) return false
        if (match.coverage != null && match.coverage == other.match.coverage) return true
        if (suffix != other.suffix) return false
        if (exact == "" || other.exact == "") return titleAnchor && exact == other.exact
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

/** One pass over the whole candidate bucket, including unavailable-to-the-reader copies such as hidden groups. */
class ChapterConflicts {
    private var volume: String? = null
    private var language: String? = null
    var multipleVolumes = false
        private set
    private var multipleLanguages = false

    fun include(label: ChapterIdentity) {
        label.volume?.let {
            if (volume != null && volume != it) multipleVolumes = true
            volume = it
        }
        label.language?.let {
            if (language != null && language != it) multipleLanguages = true
            language = it
        }
    }

    fun ambiguous(label: ChapterIdentity): Boolean =
        (multipleVolumes && label.volume == null) || (multipleLanguages && label.language == null)
}

/** Resolve unknowns against the complete source lists before the walk chooses a representative. */
class ChapterCandidates<T>(
    chapters: List<T>,
    number: (T) -> Double,
    name: (T) -> String,
    match: (T) -> ChapterMatch,
    key: (T) -> Any? = { null },
) {
    private val labels = IdentityHashMap<T, ChapterIdentity>(chapters.size)
    private val ambiguous = Collections.newSetFromMap(IdentityHashMap<T, Boolean>())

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
                buckets.getOrPut(chapterNumberKey(identity.number), ::ChapterConflicts).include(identity)
            }
            key(chapter)?.let { buckets.getOrPut(it, ::ChapterConflicts).include(identity) }
        }
        for (chapter in chapters) {
            if (chapter in ambiguous) continue
            val identity = labels.getValue(chapter)
            if (buckets[chapterNumberKey(identity.number)]?.ambiguous(identity) == true ||
                key(chapter)?.let { buckets[it]?.ambiguous(identity) } == true
            ) {
                ambiguous.add(chapter)
            }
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

    fun eligible(item: T): Boolean = item !in ambiguous

    fun compatible(first: T, second: T, title: Boolean): Boolean =
        first !in ambiguous && second !in ambiguous &&
            labels.getValue(first).compatible(labels.getValue(second), title)
}
