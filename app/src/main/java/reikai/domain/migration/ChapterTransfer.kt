package reikai.domain.migration

import reikai.domain.chapter.ChapterConflicts
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.ChapterPosition
import reikai.domain.chapter.MAX_VARIANTS
import reikai.domain.chapter.compatibleReleaseNames
import reikai.domain.chapter.isApartFrom
import reikai.domain.chapter.isRecognizedChapterNumber
import reikai.domain.chapter.releaseTitle
import reikai.domain.chapter.restartedVolumes
import reikai.domain.chapter.sameInstallment
import reikai.domain.chapter.sameSourceNumber
import reikai.domain.novel.model.NovelChapter
import tachiyomi.domain.chapter.model.Chapter
import kotlin.time.Instant

/** Keep the release language separate from the source default. A reader can migrate a
 * series between languages, but an explicit release language still distinguishes copies. */
internal class MigrationChapter(
    val id: Long,
    url: String,
    name: String,
    number: Double,
    match: ChapterMatch,
    val read: Boolean,
    val bookmark: Boolean,
    val dateFetch: Instant,
    groups: List<String>,
    val sourceLanguage: String?,
    rawNumber: Double? = null,
) : ChapterPosition(url, name, number, groups, match) {
    val language = identity.language ?: sourceLanguage
    val printed = identity.exact?.takeIf { it.isNotEmpty() && isRecognizedChapterNumber(number) }
    val confirmed = printed ?: rawNumber?.takeIf {
        identity.exact == null && it.isFinite() && it >= 0 && it == number
    }?.toString()?.removeSuffix(".0")
}

internal fun Chapter.forMigration(language: ChapterLanguage) =
    MigrationChapter(
        id, url, name, chapterNumber, match, read, bookmark, dateFetch, scanlators, language.code, suppliedNumber,
    )

internal fun NovelChapter.forMigration(language: ChapterLanguage) =
    MigrationChapter(
        id, url, name, chapterNumber, match, read, bookmark, dateFetch, scanlators, language.code, rawChapterNumber,
    )

internal class ChapterTransfer(
    val from: MigrationChapter,
    val to: MigrationChapter,
    val readOnly: Boolean = false,
    alignedRead: Boolean = false,
    val unique: Boolean = true,
    val dateFetch: Instant = from.dateFetch,
) {
    val read = to.read || ((from.read || alignedRead) && !to.identity.match.explicitUnread)
    val bookmark = to.bookmark || (!readOnly && from.bookmark)
}

private class Candidate {
    private var rank = -1
    val compatible get() = rank >= 2
    var unique = true
        private set
    var choice: MigrationChapter? = null
        private set
    private var priority = -1

    fun offer(chapter: MigrationChapter, score: Int, listed: Boolean = true) {
        if (score < rank) return
        unique = score > rank
        val next = (if (listed) 2 else 0) + (if (chapter.read) 1 else 0)
        if (!unique && next <= priority) return
        choice = chapter
        priority = next
        rank = score
    }
}

private fun List<MigrationChapter>.oneLanguage() = mapNotNullTo(hashSetOf()) { it.language }.size <= 1

/** Tied uploads can carry activity once. Only a unique match can carry a manual decision. */
internal fun matchedSourceChapters(
    current: List<MigrationChapter>,
    target: List<MigrationChapter>,
    listed: Set<Long>? = null,
    hidden: (url: String) -> Boolean = { false },
): List<ChapterTransfer> {
    val origin = current.firstOrNull()?.sourceLanguage
    val destination = target.firstOrNull()?.sourceLanguage
    val translated = origin != null && destination != null && origin != destination &&
        current.oneLanguage() && target.oneLanguage()

    val restarted = restartedVolumes(current.map { it.identity }) + restartedVolumes(target.map { it.identity })
    fun MigrationChapter.fits(other: MigrationChapter) =
        sameInstallment(other) && !identity.isApartFrom(other.identity, restarted) &&
            identity.extra == other.identity.extra &&
            (translated || language == null || other.language == null || language == other.language)

    fun MigrationChapter.key() = if (translated) confirmed else printed
    fun MigrationChapter.caption() = name.trim().lowercase()
    val oldTitles = current.groupBy { it.caption() }
    val titles = mutableMapOf<MigrationChapter, MigrationChapter>()
    // The same full name, once on each side, outranks a number: a source can count a prologue as 1.
    val named = mutableMapOf<MigrationChapter, MigrationChapter>()
    for ((name, rows) in target.groupBy { it.caption() }) {
        if (name.isEmpty()) continue
        val from = oldTitles[name]?.singleOrNull() ?: continue
        val to = rows.singleOrNull() ?: continue
        if (from.identity.exact.isNullOrEmpty() && to.identity.exact.isNullOrEmpty() && from.fits(to)) {
            titles[to] = from
        } else if (from.printed != null && from.printed == to.printed && releaseTitle(name).isNotBlank() &&
            from.fits(to)
        ) {
            named[to] = from
        }
    }

    // One site writes the number and the other only the title: both must agree, since either alone is weak.
    fun List<MigrationChapter>.byTitle(taken: Collection<MigrationChapter>) =
        filterNot { it in taken || it.identity.unsure || it.identity.exact == "" }
            .groupBy { releaseTitle(it.caption()) }.filterKeys(String::isNotBlank)
    val left = current.byTitle(named.values + titles.values)
    for ((title, rows) in target.byTitle(named.keys + titles.keys)) {
        val from = left[title]?.singleOrNull() ?: continue
        val to = rows.singleOrNull() ?: continue
        if ((from.identity.exact == null) != (to.identity.exact == null) && isRecognizedChapterNumber(to.number) &&
            sameSourceNumber(from.number, to.number) && from.fits(to)
        ) {
            titles[to] = from
        }
    }

    val owners = mutableMapOf<MigrationChapter, Candidate>()
    val destinations = mutableMapOf<MigrationChapter, Candidate>()
    val read = mutableMapOf<MigrationChapter, MigrationChapter>()
    // Every upload of a chapter the series already had is as old as that chapter, or Updates lists it as new.
    val known = mutableMapOf<MigrationChapter, MigrationChapter>()
    val supported = hashSetOf<String>()
    val agreed = hashSetOf<String>()
    named.keys.mapTo(agreed) { it.printed!! }
    supported += agreed
    val claimed = named.values.toSet() + titles.values
    val numbered = current.groupBy { it.key() }
    for ((number, targets) in target.groupBy { it.key() }) {
        if (number == null) continue
        val sources = numbered[number] ?: continue
        if (sources.size > MAX_VARIANTS || targets.size > MAX_VARIANTS) continue
        val conflict = ChapterConflicts()
        sources.forEach { conflict.include(it.identity) }
        targets.forEach { conflict.include(it.identity) }
        for (to in targets) {
            if (conflict.ambiguous(to.identity, restarted)) continue
            for (from in sources) {
                if (conflict.ambiguous(from.identity, restarted) || !from.fits(to)) continue
                val printed = from.printed != null && to.printed != null
                if (!printed && from.number != to.number) continue
                val corrected = from.identity.match.corrected || to.identity.match.corrected
                val compatible = compatibleReleaseNames(from.name, to.name, corrected)
                val pinned = to in named || to in titles || from in claimed
                if (!compatible &&
                    (pinned || corrected || from.identity.partial || number.toLongOrNull() == null)
                ) {
                    continue
                }
                if (from.read) read[to] = from
                // A translated caption can establish a read, never ownership from a supplied index.
                if (!printed) continue
                // Only the owner takes a hide, and an older copy without it would show a hidden merged chapter again.
                if (compatible && !hidden(from.url)) known.putIfAbsent(to, from)
                agreed += number
                supported += number
                if (pinned) continue
                val score = when {
                    from.name.trim().equals(to.name.trim(), ignoreCase = true) -> 4
                    compatible -> 2
                    else -> 0
                } + if (from.groups.isNotEmpty() && from.groups == to.groups) 1 else 0
                owners.getOrPut(to, ::Candidate).offer(from, score, listed == null || from.id in listed)
                destinations.getOrPut(from, ::Candidate).offer(to, score)
            }
        }
    }

    // Count each common numbered slot once, regardless of upload count. Missing numbers
    // say nothing about whether two otherwise identical unnumbered titles correspond.
    fun List<MigrationChapter>.numbers() = mapNotNullTo(hashSetOf()) { it.printed }
    val shared = current.numbers().intersect(target.numbers())
    val allowTitles = titles.size + agreed.size >= shared.size - agreed.size
    return target.mapNotNull { to ->
        // A changed caption needs a second, independent chapter to establish ownership.
        val candidate = owners[to]
        val exact = candidate?.choice?.takeIf { from ->
            destinations[from]?.choice === to && (candidate.compatible || supported.any { it != to.printed })
        }
        val owner = named[to] ?: exact ?: titles[to]?.takeIf { allowTitles }
        val donor = read[to]
        val same = known[to]
        when {
            owner != null -> ChapterTransfer(
                owner,
                to,
                alignedRead = donor != null,
                unique = exact == null || (candidate?.unique == true && destinations.getValue(owner).unique),
            )
            donor != null || same != null ->
                ChapterTransfer(donor ?: same!!, to, readOnly = true, dateFetch = (same ?: to).dateFetch)
            else -> null
        }
    }
}
