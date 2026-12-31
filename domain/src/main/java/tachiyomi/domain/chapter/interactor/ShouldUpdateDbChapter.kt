package tachiyomi.domain.chapter.interactor

import dev.zacsweers.metro.Inject
import tachiyomi.domain.chapter.model.Chapter

@Inject
class ShouldUpdateDbChapter {

    fun await(dbChapter: Chapter, sourceChapter: Chapter): Boolean {
        return dbChapter.scanlator != sourceChapter.scanlator || // RK: display credit
            dbChapter.scanlators != sourceChapter.scanlators ||
            dbChapter.name != sourceChapter.name ||
            dbChapter.dateUpload != sourceChapter.dateUpload ||
            dbChapter.chapterNumber != sourceChapter.chapterNumber ||
            dbChapter.sourceOrder != sourceChapter.sourceOrder ||
            dbChapter.memo != sourceChapter.memo ||
            sourceChapter.tellsMoreThan(dbChapter) // RK
    }
}

/** RK: whether this listing's details or language differ from [stored]'s; a source that stops naming one keeps it. */
fun Chapter.tellsMoreThan(stored: Chapter): Boolean =
    details.differsFrom(stored.details) || match.language.let { it != null && it != stored.match.language }
