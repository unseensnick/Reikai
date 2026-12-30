package reikai.domain.migration

import reikai.domain.chapter.ChapterComparison
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.ChapterPosition
import reikai.domain.chapter.matchChapters
import reikai.domain.novel.model.NovelChapter
import tachiyomi.domain.chapter.model.Chapter
import kotlin.time.Instant

/** The chapter flag asks to copy matching activity. Positions belong to a particular edition. */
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
    rawNumber: Double?,
) : ChapterPosition(url, name, number, groups, match, rawNumber)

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
    crossSource: Boolean = true,
): List<ChapterTransfer> {
    val mode = if (crossSource) ChapterComparison.CROSS_SOURCE else ChapterComparison.MIGRATE
    val matches = matchChapters(current, target, comparison = mode)
    val owners = matches.pairs.entries.associate { it.value to it.key as MigrationChapter }
    return target.mapNotNull { to ->
        val group = matches.copies[to].orEmpty()
        val read = group.firstOrNull { (it as MigrationChapter).read } as MigrationChapter?
        val exact = owners[to]
        when {
            exact != null -> ChapterTransfer(exact, to, alignedRead = read != null)
            read != null && !to.identity.match.explicitUnread -> ChapterTransfer(read, to, readOnly = true)
            else -> null
        }
    }
}
