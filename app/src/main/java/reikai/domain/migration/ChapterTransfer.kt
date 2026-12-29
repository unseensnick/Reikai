package reikai.domain.migration

import reikai.domain.chapter.ChapterConflicts
import reikai.domain.chapter.ChapterIdentity
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.MAX_VARIANTS
import reikai.domain.chapter.chapterNumberKey
import reikai.domain.chapter.compatibleReleaseNames
import reikai.domain.chapter.isRecognizedChapterNumber
import reikai.domain.merge.ChapterLabel
import reikai.domain.novel.NovelChapterAggregation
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
) {
    val identity = ChapterIdentity(name, number, match)
}

internal fun Chapter.forMigration(language: ChapterLanguage) =
    MigrationChapter(id, url, name, chapterNumber, language.resolve(match), read, bookmark, dateFetch, scanlators)

internal fun NovelChapter.forMigration(language: ChapterLanguage) =
    MigrationChapter(id, url, name, chapterNumber, language.resolve(match), read, bookmark, dateFetch, scanlators)

internal class ChapterTransfer(val from: MigrationChapter, val to: MigrationChapter) {
    val read = to.read || (from.read && !to.identity.match.explicitUnread)
    val bookmark = to.bookmark || from.bookmark
}

/** A number narrows the search. Each side must independently point to the other.
 * Exact titles and credits can resolve competing translations, never a conflicting volume or part. */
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
    val anchors = mutableMapOf<Double, ChapterIdentity>()
    val renamed = mutableListOf<ChapterTransfer>()
    for ((number, destinations) in target.index()) {
        val origins = sources[number] ?: continue
        val conflict = conflicts.getValue(number)
        // A broken extension can give its entire list the same number.
        if (origins.size > MAX_VARIANTS || destinations.size > MAX_VARIANTS) continue
        if (origins.size == 1 && destinations.size == 1) {
            val from = origins.single()
            val to = destinations.single()
            if (from.ordinaryNumber() && to.ordinaryNumber() && from.identity.compatible(to.identity) &&
                from.identity.volume == to.identity.volume && from.identity.language == to.identity.language
            ) {
                val pair = ChapterTransfer(from, to)
                if (compatibleReleaseNames(from.name, to.name, corrected = false)) {
                    anchors[from.identity.number] = from.identity
                    results += pair
                } else {
                    renamed += pair
                }
                continue
            }
        }
        for (to in destinations) {
            val from = to.bestMatch(origins, conflict) ?: continue
            if (from.bestMatch(destinations, conflict) === to) results += ChapterTransfer(from, to)
        }
    }
    if (renamed.isNotEmpty() && anchors.size >= 2) {
        val before = current.mapTo(hashSetOf()) { NovelChapterAggregation.normalizedTitle(it.name) }
        val after = target.mapTo(hashSetOf()) { NovelChapterAggregation.normalizedTitle(it.name) }
        for (pair in renamed) {
            // A translated caption may differ. A caption present under another number signals a shifted list.
            val release = pair.from.identity
            fun aligned(offset: Int): Boolean {
                val anchor = anchors[release.number + offset] ?: return false
                return anchor.volume == release.volume && anchor.language == release.language
            }
            val earlier = aligned(-1) && (aligned(-2) || aligned(1))
            if (!earlier && !(aligned(1) && aligned(2))) continue
            if (NovelChapterAggregation.normalizedTitle(pair.from.name) in after ||
                NovelChapterAggregation.normalizedTitle(pair.to.name) in before
            ) {
                continue
            }
            results += pair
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
        identity.exact?.toDoubleOrNull() == identity.number && ChapterLabel.chapterNumber(name) == identity.number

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
