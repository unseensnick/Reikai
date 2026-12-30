package reikai.domain.chapter

enum class LabelChange { NONE, INCOMPLETE, NUMBER, EDITION }

fun WrittenLabel.installment() = shape.takeUnless { subtitlePart || standaloneMarker }

fun labelChange(previous: String, next: String): LabelChange {
    if (previous == next) return LabelChange.NONE
    val old = WrittenLabel(previous)
    val new = WrittenLabel(next)
    // A subtitle ending in "Part 2", "(2)" or "Bonus" is often editorial. Explicit split listings still differ.
    if (old.installment() != new.installment() ||
        (old.shape != null && new.shape != null && old.shape != new.shape)
    ) {
        return LabelChange.EDITION
    }
    if (old.volume != null && new.volume != null && old.volume != new.volume) return LabelChange.EDITION
    val from = old.number
    val to = new.number
    if (from != null && to != null && from != to) return LabelChange.NUMBER
    // Replacing a known label with a bare one could let a later refresh reuse the address.
    if ((old.volume != null && new.volume == null) || (from != null && to == null)) return LabelChange.INCOMPLETE
    return LabelChange.NONE
}

open class ChapterPosition(
    val url: String,
    val name: String,
    val number: Double,
    val groups: List<String> = emptyList(),
    match: ChapterMatch = ChapterMatch.Empty,
    rawNumber: Double? = null,
) {
    val identity = ChapterIdentity(name, number, match)

    // A plugin-supplied number can corroborate a whole list, unlike a guessed position.
    val alignedNumber = identity.exact ?: rawNumber?.takeIf { it == number }?.toLong()?.toString()

    fun index(): Int {
        val position = number.toInt()
        return if (number == position.toDouble() && name == "Chapter $position") position else 0
    }
}

/** Some sources number chapters by list position. Only a complete ordered run of
 * unedited labels with two shifted addresses can distinguish an insertion or removal
 * from an archive gaining a permanent link for yesterday's latest chapter. */
fun positionsShifted(previous: List<ChapterPosition>, expanded: List<ChapterPosition>): Boolean {
    if (expanded.size < previous.size) return positionsShifted(expanded, previous)
    if (previous.size < 2) return false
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
        if (before !in 1..next) return false
        positions[next - 1] = before
        if (before != next) {
            shifted++
            first = minOf(first, next)
        }
    }
    // A restore adds the prologue but keeps existing download names. On replay only
    // the already inserted prefix can repeat positions in the otherwise intact run.
    val replay = previous.size == expanded.size
    if (shifted == 0 || (shifted == 1 && !replay) || !seen.containsAll(old.keys)) return false
    val start = positions[first - 1]
    var expected = 1
    for ((index, prior) in positions.withIndex()) {
        if (prior == -1 || (replay && index + 1 in start until first)) continue
        if (prior != expected++) return false
    }
    return true
}
