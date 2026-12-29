package reikai.domain.chapter

/** Return one number per release, leaving a gap wherever the tracker cannot describe the evidence. */
fun <T> List<T>.trackingNumbers(
    name: (T) -> String,
    number: (T) -> Double,
    match: (T) -> ChapterMatch,
    read: (T) -> Boolean,
): List<Double> = evaluateProgress(name, number, match, read, requireComplete = true)

/** A source may supply a part it has finished, even if another source supplies the rest.
 * Contradictory totals and overlapping volumes disqualify that source before combining reads.
 */
fun <T> List<T>.contributingParts(
    name: (T) -> String,
    number: (T) -> Double,
    match: (T) -> ChapterMatch,
    read: (T) -> Boolean,
): List<T> {
    if (none { match(it).coverage != null && read(it) }) return emptyList()
    val eligible = evaluateProgress(name, number, match, read, requireComplete = false)
    return filterIndexed { index, item -> match(item).coverage != null && eligible[index] >= 0 }
}

private fun <T> List<T>.evaluateProgress(
    name: (T) -> String,
    number: (T) -> Double,
    match: (T) -> ChapterMatch,
    read: (T) -> Boolean,
    requireComplete: Boolean,
): List<Double> {
    val identities = map { ChapterIdentity(name(it), number(it), match(it)) }
    val parts = identities.map { chapterCoverage(it.match.coverage) }
    val volumes = mutableMapOf<Float, ChapterConflicts>()
    val sets = mutableMapOf<PartSet, PartProgress>()
    identities.forEachIndexed { i, label ->
        val part = parts[i]
        val key = part?.first?.toDouble() ?: label.number
        volumes.getOrPut(chapterNumberKey(key), ::ChapterConflicts).include(label)
        if (part != null && part.last > part.first) {
            for (covered in part.first + 1..part.last) {
                volumes.getOrPut(covered.toFloat(), ::ChapterConflicts).include(label)
            }
        }
        if (part != null && part.total > 1) {
            val progress = sets.getOrPut(PartSet(part.first, label.volume, label.language), ::PartProgress)
            progress.required += part.total
            if (read(this[i])) progress.finished += part.part
        }
    }
    return identities.mapIndexed { i, label ->
        val part = parts[i]
        val value = part?.first?.toDouble() ?: label.number
        val conflicts = volumes.getValue(chapterNumberKey(value))
        if (conflicts.multipleVolumes) return@mapIndexed -1.0
        if (part != null && (part.first..part.last).any { volumes.getValue(it.toFloat()).multipleVolumes }) {
            return@mapIndexed -1.0
        }
        when {
            part != null && part.total > 1 -> {
                val progress = sets.getValue(PartSet(part.first, label.volume, label.language))
                if (progress.required.size == 1 && (!requireComplete || progress.finished.size == part.total) &&
                    read(this[i])
                ) {
                    value
                } else {
                    -1.0
                }
            }
            part != null -> if (read(this[i])) part.last.toDouble() else -1.0
            !value.isFinite() || !isRecognizedChapterNumber(value) -> -1.0
            label.match.corrected && label.match.coverage == null && conflicts.releases == 1 -> value
            (label.extra || label.partial) && !(label.standaloneTitle && conflicts.releases == 1) -> -1.0
            label.exact == null || (label.match.exactNumber == null && label.exact.toDoubleOrNull() != null) -> value
            else -> label.exact.toDoubleOrNull()?.takeIf {
                it.isFinite() && chapterNumberKey(it) == chapterNumberKey(value)
            } ?: -1.0
        }
    }
}

private data class PartSet(val chapter: Int, val volume: String?, val language: String?)

private class PartProgress {
    val required = mutableSetOf<Int>()
    val finished = mutableSetOf<Int>()
}
