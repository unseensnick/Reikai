package reikai.domain.chapter

import tachiyomi.domain.chapter.service.ChapterRecognition
import java.util.TreeSet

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
    var hasDecimalSpan = false
    val parts = identities.mapIndexedTo(ArrayList<ChapterCoverage?>(size)) { i, label ->
        if (label.match.coverage != null) return@mapIndexedTo chapterCoverage(label.match.coverage)
        val span = label.listedRange(name(this[i]))
        if (span != null && label.number % 1 != 0.0) hasDecimalSpan = true
        span
    }
    // ChapterRecognition reads "45-46" as 45.46. Require an adjacent span before interpreting
    // such a decimal as a range, since a single source can also use dashes for fractional numbers.
    if (hasDecimalSpan) {
        val starts = hashSetOf<PartSet>()
        val ends = hashSetOf<PartSet>()
        parts.forEachIndexed { i, span ->
            if (span != null && span.first < span.last) {
                val label = identities[i]
                starts += PartSet(span.first, label.volume, label.language)
                ends += PartSet(span.last, label.volume, label.language)
            }
        }
        parts.forEachIndexed { i, span ->
            val label = identities[i]
            if (span != null && label.match.coverage == null && label.number % 1 != 0.0 &&
                PartSet(span.first - 1, label.volume, label.language) !in ends &&
                PartSet(span.last + 1, label.volume, label.language) !in starts
            ) {
                parts[i] = null
            }
        }
    }
    val volumes = mutableMapOf<Float, ChapterConflicts>()
    val sets = mutableMapOf<PartSet, PartProgress>()
    identities.forEachIndexed { i, label ->
        val part = parts[i]
        val key = part?.first?.toDouble() ?: label.trackingValue()
        volumes.getOrPut(chapterNumberKey(key), ::ChapterConflicts).include(label)
        if (label.shape?.startsWith("part:") == true && key % 1 != 0.0) {
            volumes.getOrPut(key.toInt().toFloat(), ::ChapterConflicts).include(label)
        }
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
    val listed = if (requireComplete) listedProgress(identities, volumes, sets.keys, read) else emptyMap()
    return identities.mapIndexed { i, label ->
        val part = parts[i]
        val value = part?.first?.toDouble() ?: label.trackingValue()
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
            i in listed -> listed.getValue(i)
            !value.isFinite() || !isRecognizedChapterNumber(value) -> -1.0
            label.match.corrected && label.match.coverage == null && conflicts.releases == 1 -> value
            (label.extra || label.partial) && !(label.standaloneTitle && conflicts.releases == 1) -> -1.0
            label.unsure -> -1.0
            label.exact == null || (label.match.exactNumber == null && label.exact.toDoubleOrNull() != null) -> value
            else -> label.exact.toDoubleOrNull()?.takeIf {
                it.isFinite() && chapterNumberKey(it) == chapterNumberKey(value)
            } ?: -1.0
        }
    }
}

// ChapterRecognition can encode the "Part 2" of a subtitle as .2. Count siblings
// under the written number, without rounding a supplied decimal or a correction.
fun ChapterIdentity.trackingValue(): Double {
    if (!standaloneTitle || match.corrected || match.exactNumber != null || number % 1 == 0.0) return number
    val chapter = exact?.toIntOrNull() ?: return number
    val text = shape?.takeIf { it.startsWith("part:") } ?: return number
    val part = ChapterRecognition.parsePart(text.substringAfter(':').substringBefore(':'))
    return if (isPartNumber(chapter, part)) chapter.toDouble() else number
}

/** Which part of its chapter this release is, by hand or by its name; null for a whole one. */
fun ChapterIdentity.partIndex(): Int? = when (val set = chapterCoverage(match.coverage)) {
    null -> shape?.takeIf { it.startsWith("part:") }?.split(':')?.get(1)?.let(ChapterRecognition::parsePart)?.takeIf {
        it >
            0
    }
    else -> set.part.takeIf { set.total > 1 }
}

private fun ChapterIdentity.isPartNumber(chapter: Int, part: Int) = number == chapter.toDouble() ||
    (part in 1..9 && chapterNumberKey(number) == chapterNumberKey(chapter + part / 10.0))

private fun ChapterIdentity.listedRange(name: String): ChapterCoverage? {
    val text = shape ?: return null
    if (match.corrected || extra || !text.startsWith("range:")) return null
    val (_, left, right) = text.split(':')
    if (isLooseSpan(name)) return null
    val first = left.toIntOrNull() ?: return null
    val last = right.toIntOrNull() ?: return null
    if (number != first.toDouble() && number != last.toDouble() &&
        chapterNumberKey(number) != "$first.$right".toFloatOrNull()
    ) {
        return null
    }
    // "4 - 5" can mean volume 4, chapter 5. Only a chapter prefix disambiguates that separator.
    if (volume != null && !ChapterRecognition.chapterPrefix.containsMatchIn(name.lowercase().substringBefore(left))) {
        return null
    }
    return chapterCoverage("$first:$last:1:1")
}

private data class PartSet(val chapter: Int, val volume: String?, val language: String?)

private class ListedParts {
    val rows = mutableListOf<Int>()
    val finished = mutableSetOf<Int>()
    val totals = mutableSetOf<Int>()
    var highest = 0
}

// A read of the next instalment must be able to send the previous number even when the caller
// selected only the newly read row. Never turn that inference into a local read or a confirmed part.
private fun <T> List<T>.listedProgress(
    labels: List<ChapterIdentity>,
    volumes: Map<Float, ChapterConflicts>,
    confirmed: Set<PartSet>,
    read: (T) -> Boolean,
): Map<Int, Double> {
    val sets = mutableMapOf<PartSet, ListedParts>()
    labels.forEachIndexed { i, label ->
        val shape = label.shape ?: return@forEachIndexed
        if (label.match.coverage != null || label.extra || label.match.corrected ||
            label.subtitlePart || !shape.startsWith("part:")
        ) {
            return@forEachIndexed
        }
        val (_, index, count) = shape.split(':')
        val part = ChapterRecognition.parsePart(index)
        val chapter = label.number.toInt()
        if (label.standaloneTitle && volumes[chapter.toFloat()]?.releases == 1) return@forEachIndexed
        val key = PartSet(chapter, label.volume, label.language)
        if (chapter !in 1..9_999_999 || label.exact.isNullOrEmpty() || part !in 1..1000 ||
            !label.isPartNumber(chapter, part) || key in confirmed ||
            volumes[chapter.toFloat()]?.multipleVolumes == true
        ) {
            return@forEachIndexed
        }
        val progress = sets.getOrPut(key, ::ListedParts)
        progress.highest = maxOf(progress.highest, part)
        if (count.isNotEmpty()) progress.totals += count.toIntOrNull() ?: 0
        if (read(this[i])) {
            progress.finished += part
            progress.rows += i
        }
    }
    if (sets.isEmpty()) return emptyMap()
    val started = mutableMapOf<Pair<String?, String?>, TreeSet<Int>>()
    for ((key, progress) in sets) {
        if (progress.rows.isEmpty() || progress.totals.size > 1) continue
        val total = progress.totals.singleOrNull()
        if (total != null && (total !in 2..1000 || total < progress.highest)) continue
        started.getOrPut(key.volume to key.language) { TreeSet() }.add(key.chapter)
    }
    return buildMap {
        for ((key, progress) in sets) {
            val numbers = started[key.volume to key.language] ?: continue
            if (key.chapter !in numbers) continue
            val total = progress.totals.singleOrNull() ?: progress.highest
            val complete = total >= 2 && progress.finished.size == total
            val number = when {
                complete || numbers.last() > key.chapter -> key.chapter
                else -> numbers.lower(key.chapter) ?: continue
            }
            for (i in progress.rows) put(i, number.toDouble())
        }
    }
}

private class PartProgress {
    val required = mutableSetOf<Int>()
    val finished = mutableSetOf<Int>()
}
