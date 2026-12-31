package eu.kanade.domain.manga.model

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.domain.chapter.ChapterMatch
import reikai.domain.entry.ChapterDetails
import reikai.domain.entry.SourceDetails
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.ContentRating
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRating
import tachiyomi.domain.manga.model.PreferredReadingMode

/** What a download tells other readers of a chapter, in the fields ComicInfo has for it. */
class ComicInfoDetailsTest {

    @Test
    fun `the source's details reach the file, the chapter's language ahead of the series'`() {
        val manga = Manga.create().copy(
            title = "T",
            details = SourceDetails(
                language = "en",
                contentRating = ContentRating.Mature,
                rating = MangaRating(87),
                preferredReadingMode = PreferredReadingMode.RightToLeft,
            ),
        )
        val chapter = Chapter.create().copy(
            name = "Vol.3 Ch.19",
            match = ChapterMatch(language = "fr"),
            details = ChapterDetails(note = "Side story"),
        )

        val info = getComicInfo(manga, chapter, emptyList(), null, "Source", pageCount = 12)

        listOf(
            info.languageISO?.value,
            info.notes?.value,
            info.volume?.value,
            info.pageCount?.value,
            info.manga?.value,
            info.ageRating?.value,
            info.communityRating?.value,
        ) shouldBe listOf("fr", "Side story", "3", "12", "YesAndRightToLeft", "Mature 17+", "4.4")
    }

    @Test
    fun `a source that tells nothing leaves them out`() {
        val info = getComicInfo(Manga.create(), Chapter.create(), emptyList(), null, "Source")

        listOf(info.languageISO, info.notes, info.volume, info.pageCount, info.manga, info.ageRating)
            .filterNotNull() shouldBe emptyList()
    }
}
