package reikai.domain.chapter

enum class LabelChange { NONE, INCOMPLETE, CONFLICT }

fun labelChange(previous: String, next: String, corrected: Boolean): LabelChange {
    if (previous == next) return LabelChange.NONE
    val old = WrittenLabel(previous)
    val new = WrittenLabel(next)
    if (old.extra != new.extra || old.shape != new.shape) return LabelChange.CONFLICT
    if (old.volume != null && new.volume != null && old.volume != new.volume) return LabelChange.CONFLICT
    val from = old.number
    val to = new.number
    if (from != null && to != null && from != to && (!corrected || from.last().isLetter() || to.last().isLetter())) {
        return LabelChange.CONFLICT
    }
    // Replacing a known label with a bare one could let a later refresh reuse the address.
    if ((old.volume != null && new.volume == null) || (from != null && to == null)) return LabelChange.INCOMPLETE
    return LabelChange.NONE
}

private val unnamed = Regex("""(?i)^(?:chapter|ch|episode|ep)\.?$""")

/** A release at an unchanged source address may gain a subtitle or a new list position.
 * Callers with raw source evidence can distinguish a changed number from display rounding. */
fun sameChapterAtAddress(
    previous: String,
    next: String,
    previousNumber: Double,
    nextNumber: Double,
    corrected: Boolean,
    creditChanged: Boolean,
    numbersConflict: Boolean = previousNumber != nextNumber,
): Boolean {
    if (previous.isBlank() || next.isBlank()) return false
    if (previous != next) {
        if ((creditChanged && !compatibleReleaseNames(previous, next, corrected)) || unnamed.matches(previous.trim()) ||
            unnamed.matches(next.trim())
        ) {
            return false
        }
        if (labelChange(previous, next, corrected) != LabelChange.NONE) return false
    }
    if (corrected || !numbersConflict) return true
    // List positions can shift, but a changed fraction can designate a different installment.
    return !creditChanged && previous == next && previousNumber % 1.0 == 0.0 && nextNumber % 1.0 == 0.0
}

class ChapterPosition(
    val url: String,
    val name: String,
    val number: Double,
    val groups: List<String>,
    val credit: String? = null,
) {
    fun index(): Int {
        val position = number.toInt()
        return if (number == position.toDouble() && name == "Chapter $position") position else 0
    }
}

/** Some sources number chapters by list position. Only a complete ordered run of
 * unedited labels with at least two shifted addresses can establish an insertion. */
fun positionsShifted(previous: List<ChapterPosition>, expanded: List<ChapterPosition>): Boolean {
    if (previous.size < 2 || expanded.size < previous.size) return false
    val old = previous.associateBy { it.url }
    if (old.size != previous.size) return false
    val seen = hashSetOf<String>()
    val positions = IntArray(expanded.size)
    var shifted = 0
    var first = Int.MAX_VALUE
    for (entry in expanded) {
        val next = entry.index()
        if (next !in 1..positions.size || positions[next - 1] != 0 || !seen.add(entry.url)) return false
        val prior = old[entry.url]
        if (prior == null) {
            positions[next - 1] = -1
            continue
        }
        val before = prior.index()
        if (before !in 1..next || prior.groups != entry.groups || prior.credit != entry.credit) return false
        positions[next - 1] = before
        if (before != next) {
            shifted++
            first = minOf(first, next)
        }
    }
    if (shifted < 2 || !seen.containsAll(old.keys)) return false
    // A restore adds the prologue but keeps existing download names. On replay only
    // the already inserted prefix can repeat positions in the otherwise intact run.
    val replay = previous.size == expanded.size
    val start = positions[first - 1]
    var expected = 1
    for ((index, prior) in positions.withIndex()) {
        if (prior == -1 || (replay && index + 1 in start until first)) continue
        if (prior != expected++) return false
    }
    return true
}
