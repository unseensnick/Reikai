package reikai.domain.migration

import reikai.domain.chapter.ChapterAlignment
import reikai.domain.chapter.ChapterConflicts
import reikai.domain.chapter.ChapterIdentity
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.MAX_VARIANTS
import reikai.domain.chapter.chapterNumberKey
import reikai.domain.chapter.compatibleReleaseNames
import reikai.domain.chapter.isRecognizedChapterNumber
import reikai.domain.novel.model.NovelChapter
import tachiyomi.domain.chapter.model.Chapter
import kotlin.time.Instant

/** The chapter flag asks to copy matching activity. Positions belong to a particular edition. */
internal class MigrationChapter(
    val id: Long,
    val url: String,
    val name: String,
    number: Double,
    match: ChapterMatch,
    val read: Boolean,
    val bookmark: Boolean,
    val dateFetch: Instant,
    val groups: List<String>,
    rawNumber: Double?,
) {
    val identity = ChapterIdentity(name, number, match)

    // Recognition can fill a position for a caption with no number. Only an agreeing plugin
    // number can replace a missing label, and only for the whole-list comparison.
    val alignedNumber = identity.exact ?: rawNumber?.takeIf { it == number }?.toLong()?.toString()
}

internal fun Chapter.forMigration(language: ChapterLanguage) =
    MigrationChapter(id, url, name, chapterNumber, language.resolve(match), read, bookmark, dateFetch, scanlators, null)

internal fun NovelChapter.forMigration(language: ChapterLanguage) =
    MigrationChapter(
        id, url, name, chapterNumber, language.resolve(match), read, bookmark, dateFetch, scanlators, rawChapterNumber,
    )

internal class ChapterTransfer(
    val from: MigrationChapter,
    val to: MigrationChapter,
    val readOnly: Boolean = false,
    alignedRead: Boolean = false,
) {
    val read = to.read || ((from.read || alignedRead) && !to.identity.match.explicitUnread)
    val bookmark = to.bookmark || (!readOnly && from.bookmark)
    val dateFetch = if (readOnly) to.dateFetch else from.dateFetch
}

/** Only one-to-one matches can carry release-specific activity. If a number has several uploads
 * on either source, an aligned list can still establish that the chapter was read. */
internal fun matchedSourceChapters(
    current: List<MigrationChapter>,
    target: List<MigrationChapter>,
): List<ChapterTransfer> {
    val conflicts = mutableMapOf<Float, ChapterConflicts>()
    fun List<MigrationChapter>.index() =
        filter { it.identity.number.isFinite() && isRecognizedChapterNumber(it.identity.number) }
            .groupBy {
                val bucket = chapterNumberKey(it.identity.number)
                conflicts.getOrPut(bucket, ::ChapterConflicts).include(it.identity)
                bucket
            }

    val sources = current.index()
    val results = mutableListOf<ChapterTransfer>()
    val alignment = ChapterAlignment(current.map { it.name to it.identity }, target.map { it.name to it.identity })
    fun List<MigrationChapter>.singleLanguage() = mapNotNullTo(hashSetOf()) { it.identity.language }.size <= 1
    val translated = alignment.aligned && current.singleLanguage() && target.singleLanguage()
    for ((number, destinations) in target.index()) {
        val origins = sources[number] ?: continue
        val conflict = conflicts.getValue(number)
        // A broken extension can give its entire list the same number.
        if (origins.size > MAX_VARIANTS || destinations.size > MAX_VARIANTS) continue
        val primary = origins.singleOrNull() ?: origins.firstOrNull { it.read }
        for (to in destinations) {
            val exact = to.bestMatch(origins, conflict)?.takeIf { it.bestMatch(destinations, conflict) === to }
            // An exact match owns the history. Another upload can still prove the chapter was read.
            val identical = origins.size > 1 && origins.all { it.name == to.name }
            val aligned = (alignment.aligned || identical) && to.ordinaryNumber() &&
                !conflict.multipleVolumes && !conflict.ambiguous(to.identity) &&
                origins.all {
                    it.ordinaryNumber() && it.alignedNumber == to.alignedNumber && !conflict.ambiguous(it.identity) &&
                        (translated || it.identity.language == to.identity.language)
                }
            if (exact != null) {
                results += ChapterTransfer(exact, to, alignedRead = aligned && primary?.read == true)
            } else if (aligned && primary != null) {
                val readOnly = origins.size > 1 || destinations.size > 1
                if (!readOnly || (primary.read && !to.identity.match.explicitUnread)) {
                    results += ChapterTransfer(primary, to, readOnly)
                }
            }
        }
    }

    fun List<MigrationChapter>.unnumbered() = filter {
        !isRecognizedChapterNumber(it.identity.number) && it.identity.exact.isNullOrEmpty() &&
            it.name.any(Char::isLetter)
    }.groupBy { it.name.trim().lowercase() }

    val byTitle = current.unnumbered()
    if (byTitle.isNotEmpty()) {
        for ((title, choices) in target.unnumbered()) {
            val from = byTitle[title]?.singleOrNull() ?: continue
            val to = choices.singleOrNull() ?: continue
            if (from.identity.compatible(to.identity, titleAnchor = true)) results += ChapterTransfer(from, to)
        }
    }
    return results
}

private fun MigrationChapter.ordinaryNumber(): Boolean =
    !identity.extra && !identity.partial && !identity.match.corrected &&
        identity.number > 0 && identity.number % 1 == 0.0 &&
        alignedNumber?.toDoubleOrNull() == identity.number

private fun MigrationChapter.bestMatch(
    choices: List<MigrationChapter>,
    conflicts: ChapterConflicts,
): MigrationChapter? {
    if (identity.exact.isNullOrEmpty() || conflicts.ambiguous(identity)) return null
    var best: MigrationChapter? = null
    var score = -1
    for (other in choices) {
        val corrected = identity.match.corrected || other.identity.match.corrected
        if (other.identity.exact.isNullOrEmpty() || conflicts.ambiguous(other.identity) ||
            !identity.compatible(other.identity) || !compatibleReleaseNames(name, other.name, corrected)
        ) {
            continue
        }
        val rank = (if (name.trim().equals(other.name.trim(), ignoreCase = true)) 2 else 0) +
            (if (groups.isNotEmpty() && groups == other.groups) 1 else 0)
        if (rank >= score) {
            best = if (rank == score) null else other
            score = rank
        }
    }
    return best
}
