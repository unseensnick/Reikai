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
) {
    val identity = ChapterIdentity(name, number, match)
    internal val part = identity.shape.takeUnless { identity.standaloneTitle }
    internal val season = seasonLabel.find(name)?.groupValues?.get(1)?.toIntOrNull()
}

// Never after an apostrophe, where the "s" ends a word ("Devil's 3")
private val seasonLabel = Regex("""(?i)(?<!['’])\b(?:season|s)[ ._-]*(\d+)\b""")

fun ChapterPosition.sameInstallment(other: ChapterPosition): Boolean {
    val a = identity
    val b = other.identity
    return (a.volume == null || b.volume == null || a.volume == b.volume) &&
        (a.language == null || b.language == null || a.language == b.language) &&
        (season == null || other.season == null || season == other.season) && part == other.part
}
