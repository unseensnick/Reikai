package reikai.presentation.reader.settings

import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.ImproveEnglish
import reikai.presentation.ComposeTestHost
import reikai.presentation.reader.ProgressMode
import reikai.presentation.reader.ReaderTranslation
import reikai.presentation.reader.TranslateAsk
import reikai.translate.TranslationStatus

/** The reader sheet's Translation tab sets this series' own switch and shows the language translated into. */
@RunWith(RobolectricTestRunner::class)
class ReaderTranslationPageTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a tap on Show original sets this series to show its original`() {
        val own = MutableStateFlow<Boolean?>(null)
        val translation = object : ReaderTranslation {
            override val isOn = flowOf(true)
            override val status = flowOf(TranslationStatus.Off)
            override val own = own
            override fun setOwn(on: Boolean?) {
                own.value = on
            }
            override fun retry() = Unit
            override suspend fun ask(switchedOn: Boolean) = null
            override fun translate(ask: TranslateAsk, more: Int, onCountLost: () -> Unit) = Unit
            override val chaptersLeft = flowOf(0)
            override fun stopChaptersLeft() = Unit

            override fun progress(chapterId: Long) = flowOf(null)

            override val progressMode = ProgressMode.BLOCKING

            override val bilingual = flowOf(false)

            override fun setBilingual(on: Boolean) = Unit
            override val targetLanguage = flowOf("")
            override fun setTargetLanguage(code: String) = Unit
            override val improveEnglish = flowOf<ImproveEnglish.Menu?>(null)
            override fun setImproveEnglish(scope: ImproveEnglish.Scope, on: Boolean?) = Unit
        }
        compose.setContent { ComposeTestHost { ReaderTranslationPage(translation) } }

        compose.onNodeWithText("Show original").performClick()
        compose.waitForIdle()

        compose.onNodeWithText("Translate every series into").assertExists()
        own.value shouldBe false
        compose.onNodeWithText("Show original").assertIsSelected()
    }
}
