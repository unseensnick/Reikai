package reikai.domain.migration

import reikai.domain.chapter.ChapterConflicts
import reikai.domain.chapter.ChapterIdentity
import reikai.domain.chapter.ChapterLanguage
import reikai.domain.chapter.ChapterMatch
import reikai.domain.chapter.chapterNumberKey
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

/** A number narrows the search. The labels and credits must agree and identify one release in each list. */
internal fun matchedSourceChapters(
    current: List<MigrationChapter>,
    target: List<MigrationChapter>,
): List<ChapterTransfer> {
    val conflicts = mutableMapOf<Float, ChapterConflicts>()
    fun List<MigrationChapter>.index(): Map<Release, List<MigrationChapter>> =
        filter { it.identity.number.isFinite() && isRecognizedChapterNumber(it.identity.number) }
            .groupBy {
                val identity = it.identity
                val bucket = chapterNumberKey(identity.number)
                conflicts.getOrPut(bucket, ::ChapterConflicts).include(identity)
                Release(bucket, it.name.trim().lowercase(), identity.volume, identity.language, identity.exact)
            }

    val sources = current.index()
    return target.index().mapNotNull { (key, candidates) ->
        val from = sources[key]?.singleOrNull() ?: return@mapNotNull null
        val to = candidates.singleOrNull() ?: return@mapNotNull null
        if (key.name.isEmpty() || key.exact.isNullOrEmpty() || conflicts.getValue(key.number).ambiguous(to.identity) ||
            !from.identity.compatible(to.identity) || from.groups != to.groups
        ) {
            return@mapNotNull null
        }
        ChapterTransfer(from, to)
    }
}

private data class Release(
    val number: Float,
    val name: String,
    val volume: String?,
    val language: String?,
    val exact: String?,
)
