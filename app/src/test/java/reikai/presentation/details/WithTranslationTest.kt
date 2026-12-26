package reikai.presentation.details

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.library.LabelledTag
import reikai.domain.library.StoredType
import reikai.translate.DetailsTranslationApp
import reikai.translate.PageTexts

/** The translation laid over a details page: shown in the originals' place, which stay what the page is known by. */
class WithTranslationTest {

    private val row = detailsChapter(1, "제1장", 1.0)

    private val page = loadedDetails(listOf(row)).let {
        it.copy(
            details = it.details.copy(
                header = it.details.header.copy(title = "제목"),
                description = "설명",
                tags = listOf(LabelledTag("판타지", "판타지"), LabelledTag("Mine", "무협")),
            ),
            pageTexts = PageTexts(DetailsTranslationApp.seriesOf(StoredType.MANGA), "제목", "설명", listOf("판타지")),
        )
    }

    private val translated = DetailsPageShown(
        line = DetailsTranslationLine.Translated(emptySet()),
        texts = mapOf("제목" to "Title", "설명" to "Description", "판타지" to "Fantasy", "Mine" to "Not mine"),
        names = mapOf(1L to "Chapter 1"),
    )

    private fun EntryDetailsScreenState.loaded() = this as EntryDetailsScreenState.Loaded

    private fun EntryDetailsScreenState.Loaded.row() = chapters.items.single() as EntryChapterListItem.Chapter

    @Test
    fun `the title, description, tags and names show translated`() {
        val shown = page.withTranslation(translated).loaded()

        shown.details.header.shownTitle shouldBe "Title"
        shown.details.translatedDescription shouldBe "Description"
        shown.details.tags?.map { it.shown } shouldBe listOf("Fantasy", "Mine")
        shown.row().shownName shouldBe "Chapter 1"
    }

    @Test
    fun `the originals stay for search, sharing and file names`() {
        val shown = page.withTranslation(translated).loaded()

        shown.details.header.title shouldBe "제목"
        shown.details.description shouldBe "설명"
        shown.details.tags?.map { it.label } shouldBe listOf("판타지", "Mine")
        shown.row().name shouldBe "제1장"
    }

    @Test
    fun `a picked volume's rows are asked for first, each once`() {
        val other = detailsChapter(2, "제2장", 2.0)
        val picked = page.copy(
            chapters = page.chapters.copy(items = listOf(row, other)),
            volumeViews = DetailsVolumeViews(items = listOf(other)),
        )

        picked.toTranslate().rows shouldBe listOf(2L, 1L)
    }

    @ParameterizedTest(name = "refreshing {0}, novel page loading {1}: {2}")
    @CsvSource("false, false, false", "true, false, true", "false, true, true")
    fun `a page waits for its chapters while they are fetched`(isRefreshing: Boolean, isPage: Boolean, waits: Boolean) {
        val pages = NovelPageSelectorCapability(pages = listOf("1", "2"), pageIndex = 1, isPageLoading = isPage)
        val fetching = page.copy(
            isRefreshing = isRefreshing,
            capabilities = EntryCapabilities(novelPageSelector = pages),
        )

        fetching.toTranslate().isLoading shouldBe waits
    }

    // The name kept with the list is the one the reader shows too, so it wins over a finished chapter's
    @ParameterizedTest(name = "from the list {0}, finished {1}, original {2}: {3}, marked {4}")
    @CsvSource(
        "Listed, Finished, false, Listed, true",
        ", Finished, false, Finished, true",
        ", '', false, 제1장, true",
        "Listed,, false, Listed, false",
        ", Finished, true, 제1장, true",
        ",, true, 제1장, false",
    )
    fun `a row shows its translated name, and its mark whether or not the original shows`(
        listed: String?,
        finished: String?,
        isOriginal: Boolean,
        name: String,
        isMarked: Boolean,
    ) {
        val finishedPage = page.copy(chapters = page.chapters.copy(items = listOf(row.copy(translatedName = finished))))
        val names = listOfNotNull(listed).associateBy { 1L }

        val shown = finishedPage.withTranslation(
            DetailsPageShown(names = names, isOriginal = isOriginal),
        ).loaded().row()

        shown.shownName shouldBe name
        (shown.translatedName != null) shouldBe isMarked
    }
}
