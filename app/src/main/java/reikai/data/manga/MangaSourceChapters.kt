package reikai.data.manga

import eu.kanade.domain.chapter.model.copyFromSChapter
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import reikai.domain.chapter.distinctChapters
import reikai.domain.chapter.recognizeChapterNumbers
import reikai.domain.chapter.sameSourceNumber
import tachiyomi.data.chapter.ChapterSanitizer
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

/**
 * A source's chapter list as a sync stores it: one row per url, before and after the source's prepare
 * hook, names without the series title in front, numbers recognized from the whole list. Anything
 * counting a source's list outside a sync counts this, so its numbers match what a commit stores.
 */
fun List<SChapter>.toSourceChapters(
    manga: Manga,
    source: Source,
    conflicts: MutableSet<String>? = mutableSetOf(),
    stored: (String) -> Boolean = { true },
): List<Chapter> =
    distinctChapters({ it.url }, { it.chapter_number.toDouble() }, conflicts, stored) {
        with(ChapterSanitizer) { it.name.sanitize(manga.title) }
    }
        .mapIndexed { i, sChapter ->
            Chapter.create()
                .copyFromSChapter(sChapter)
                .copy(name = with(ChapterSanitizer) { sChapter.name.sanitize(manga.title) })
                .copy(mangaId = manga.id, sourceOrder = i.toLong())
                .prepared(manga, source)
        }
        // The hook may rewrite a url onto another chapter's; the first one listed keeps it.
        .distinctChapters({ it.url }, { it.chapterNumber }, conflicts, stored) { it.name }
        // As novels: only a number above zero is the source's. Many leave 0 or -1 where they know none.
        .map {
            it.copy(suppliedNumber = it.chapterNumber.takeIf { number -> number.isFinite() && number > 0.0 } ?: -1.0)
        }
        .let { chapters ->
            recognizeChapterNumbers(manga.title, chapters, { it.name }, { it.chapterNumber }) { chapter, number ->
                // The source's own is a widened float, and the recognized one is rounded
                val supplied = chapter.suppliedNumber?.let { if (sameSourceNumber(it, number)) number else it }
                chapter.copy(chapterNumber = number, suppliedNumber = supplied)
            }
        }

private fun Chapter.prepared(manga: Manga, source: Source): Chapter {
    if (source !is HttpSource) return this
    val sChapter = toSChapter()
    @Suppress("DEPRECATION")
    source.prepareNewChapter(sChapter, manga.toSManga())
    return copyFromSChapter(sChapter)
}
