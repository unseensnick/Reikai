package eu.kanade.domain.chapter.model

import eu.kanade.tachiyomi.source.model.SChapter
import mihon.core.common.extensions.toEpochMillisOrZero
import mihon.core.common.extensions.toInstantOrNull
import reikai.domain.chapter.chapterGroups
import reikai.domain.entry.chapterDetails
import reikai.domain.entry.namedLanguage
import reikai.domain.entry.putDetails
import tachiyomi.domain.chapter.model.Chapter

fun Chapter.toSChapter(): SChapter {
    return SChapter.create().also {
        it.url = url
        it.name = name
        it.date_upload = dateUpload.toEpochMillisOrZero()
        it.chapter_number = chapterNumber.toFloat()
        it.scanlators = chapterGroups(scanlators, scanlator) // RK: also read old single credits
        it.memo = memo
        it.putDetails(details, match.language) // RK
    }
}

fun Chapter.copyFromSChapter(sChapter: SChapter): Chapter {
    val groups = chapterGroups(sChapter.scanlators, sChapter.scanlator) // RK: shared with novels
    return this.copy(
        name = sChapter.name,
        url = sChapter.url,
        dateUpload = sChapter.date_upload.toInstantOrNull(),
        chapterNumber = sChapter.chapter_number.toDouble(),
        scanlator = groups.joinToString().ifEmpty { null }, // RK: keep existing download names
        scanlators = groups, // RK
        memo = sChapter.memo,
        // RK -->
        match = match.copy(language = sChapter.namedLanguage ?: match.language),
        details = sChapter.chapterDetails(),
        // RK <--
    )
}
