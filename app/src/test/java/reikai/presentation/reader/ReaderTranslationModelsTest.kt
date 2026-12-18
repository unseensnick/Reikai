package reikai.presentation.reader

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.presentation.ComposeTestHost
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStatus.Reason
import reikai.translate.page.model.PageModels
import reikai.util.mockIoDispatcher

/**
 * A chapter waiting on page models no download is fetching offers the fetch from the reader's line: Download asks
 * first with their size, Retry after a failed download starts it again at once.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ReaderTranslationModelsTest(private val case: Case) {

    @get:Rule
    val compose = createComposeRule()

    private val models = mockk<PageModels>(relaxed = true) { every { missingBytes() } returns 390_000_000L }

    // The ask sizes the download on IO, which waitForIdle does not wait for, so it runs in place here
    @Before
    fun runIoInPlace() = mockIoDispatcher(UnconfinedTestDispatcher())

    @After
    fun restoreIo() = unmockkStatic(Dispatchers::class)

    private class Graphed(base: Context, models: PageModels) :
        ContextWrapper(base),
        GraphProvider<AppGraph> {
        override val graph: AppGraph = mockk(relaxed = true) { every { pageModels } returns models }

        override fun getApplicationContext(): Context = this
    }

    @Test
    fun `the line fetches the page models, asking first only where nothing was agreed to`() {
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides Graphed(ApplicationProvider.getApplicationContext(), models),
            ) {
                ComposeTestHost {
                    ReaderTranslationLine(
                        status = TranslationStatus.Original(case.reason),
                        ownTranslation = null,
                        targetLanguage = "en",
                        onPickLanguage = {},
                        onShowOriginal = {},
                        onTranslate = {},
                        onRetry = {},
                    )
                }
            }
        }

        compose.onNodeWithText(case.line).assertExists()
        compose.onNodeWithText(case.action).performClick()
        compose.waitForIdle()
        if (case.asks) compose.onNode(hasText("Download") and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()

        verify(exactly = 1) { models.download() }
    }

    class Case(val reason: Reason, val line: String, val action: String, val asks: Boolean) {
        override fun toString() = reason.name
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases() = listOf(
            Case(Reason.MODELS_MISSING, "Translation models aren't on this phone", "Download", asks = true),
            Case(Reason.MODELS_FAILED, "Translation models could not be downloaded", "Retry", asks = false),
        ).map { arrayOf<Any>(it) }
    }
}
