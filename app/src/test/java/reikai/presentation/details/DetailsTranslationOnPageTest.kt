package reikai.presentation.details

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import reikai.domain.library.StoredType
import reikai.presentation.ComposeTestHost
import reikai.presentation.components.DownloadProgress
import reikai.translate.Billing
import reikai.translate.DetailsTranslationApp
import reikai.translate.PageTexts
import reikai.translate.Payees

/** The details page drawn with its translation: the line, the names in the rows, the overflow menu and the ask. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w360dp-h900dp")
class DetailsTranslationOnPageTest {

    @get:Rule
    val compose = createComposeRule()

    private val translation = mockk<DetailsPageTranslation>(relaxed = true)

    private fun show(shown: DetailsPageShown) = compose.setContent {
        ComposeTestHost { DetailsContentHost(translatedPage(shown, translation)).Content() }
    }

    @Test
    fun `the names show in the rows, and the line's button asks for the rest`() {
        show(PARTLY)

        compose.onNodeWithText("Chapter One").assertExists()
        compose.onNodeWithText("Translate").performClick()

        verify(exactly = 1) { translation.translate() }
    }

    @Test
    fun `Show original is in the menu while the line offers another button`() {
        show(PARTLY)

        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Show original").performClick()

        verify(exactly = 1) { translation.showOriginal(true) }
    }

    @Test
    fun `the ask's yes goes to the page's translation`() {
        show(PARTLY.copy(ask = DetailsAsk(Billing("Claude", Payees("Claude")), emptyList(), 3, 0, 1)))

        compose.onNodeWithText("3 chapter names").assertExists()
        compose.onNodeWithText("Cancel").performClick()

        verify(exactly = 1) { translation.cancelAsk() }
    }

    private companion object {
        val PARTLY = DetailsPageShown(
            line = DetailsTranslationLine.Partly,
            names = mapOf(1L to "Chapter One"),
            offersOriginal = true,
        )
    }
}

/** A page of two chapters with [shown] laid over it, as an adapter serves it. */
internal fun translatedPage(shown: DetailsPageShown, translation: DetailsPageTranslation): EntryDetailsBehavior {
    val texts = PageTexts(DetailsTranslationApp.seriesOf(StoredType.MANGA), "서윤의 이야기", "옛날 옛적에", emptyList())
    val rows = listOf(detailsChapter(1L, "제1장 서윤", 1.0), detailsChapter(2L, "제2장 서윤", 2.0))
    val page = loadedDetails(items = rows).let {
        it.copy(
            details = it.details.copy(
                header = it.details.header.copy(title = texts.title!!),
                description = texts.description,
            ),
            pageTexts = texts,
        )
    }
    return mockk<EntryDetailsBehavior>(relaxed = true).also { fake ->
        fake.servesThroughVolumeViews(MutableStateFlow(page.withTranslation(shown)), noVolumePicking())
        every { fake.downloadProgress(any()) } returns DownloadProgress.Unsupported
        every { fake.duplicateMarking } returns noDuplicateMarking()
        every { fake.translation } returns translation
    }
}
