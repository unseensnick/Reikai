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
            // RK: a source that stops naming the language keeps the stored one
            sourceChapter.details.differsFrom(dbChapter.details) ||
            sourceChapter.match.language.let { it != null && it != dbChapter.match.language }
    }
}
