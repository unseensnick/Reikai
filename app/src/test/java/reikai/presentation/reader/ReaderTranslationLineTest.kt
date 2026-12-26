package reikai.presentation.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.ImproveEnglish
import reikai.presentation.ComposeTestHost
import reikai.translate.ChapterTranslationService
import reikai.translate.TranslationStatus
import reikai.translate.engine.GoogleCloudEngine
import reikai.translate.engine.TranslationResult

/** The reader's translation line: why a chapter is shown as its original, and what to do about it. */
@RunWith(RobolectricTestRunner::class)
class ReaderTranslationLineTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a language the engine cannot translate into is changed from the line`() {
        val picked = mutableListOf<String>()
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE),
                    ownTranslation = null,
                    targetLanguage = "kl",
                    onPickLanguage = { picked += it },
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("Change language").performClick()
        compose.onNode(hasScrollAction()).performScrollToNode(hasText("German"))
        compose.onNodeWithText("German").performClick()

        picked shouldBe listOf("de")
    }

    @Test
    fun `a chapter waiting for Translate is called untranslated only with none or hardly any of it translated`() {
        var partly by mutableStateOf(true)
        var barely by mutableStateOf(false)
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Original(
                        TranslationStatus.Reason.NOT_ASKED,
                        partly = partly,
                        barely = barely,
                    ),
                    ownTranslation = null,
                    targetLanguage = "en",
                    onPickLanguage = {},
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("Not finished yet").assertExists()
        compose.onNodeWithText("Translate").assertExists()
        barely = true
        compose.onNodeWithText("Shown untranslated").assertExists()
        barely = false
        partly = false
        compose.onNodeWithText("Shown untranslated").assertExists()
    }

    /** Neither said untranslated nor offered Translate, as every page may turn out kept. */
    @Test
    fun `a chapter whose kept pages are still looked up says nothing yet`() {
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Original(TranslationStatus.Reason.CHECKING, partly = true),
                    ownTranslation = null,
                    targetLanguage = "en",
                    onPickLanguage = {},
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("Not finished yet").assertDoesNotExist()
        compose.onNodeWithText("Translate").assertDoesNotExist()
    }

    // The language translated into is not at fault, so the line offers no change of it
    @Test
    fun `a manga in a language its page reader cannot read blames the reader, not the engine`() {
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Original(TranslationStatus.Reason.UNREADABLE_LANGUAGE),
                    ownTranslation = null,
                    targetLanguage = "en",
                    onPickLanguage = {},
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("The page reader can't read this language").assertExists()
        compose.onNodeWithText("Change language").assertDoesNotExist()
    }

    @Test
    fun `a long original scrolls to its end`() {
        compose.setContent {
            ComposeTestHost { ReaderOriginalDialog(List(200) { "<p>Line $it</p>" }, onDismissRequest = {}) }
        }

        compose.onNode(hasScrollAction()).assertExists()
    }

    @Test
    fun `a dialog opened from the line is still open once the screen is recreated`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE),
                    ownTranslation = null,
                    targetLanguage = "kl",
                    onPickLanguage = {},
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }
        compose.onNodeWithText("Change language").performClick()

        restoration.emulateSavedInstanceStateRestore()

        compose.onNode(hasScrollAction()).assertExists()
    }

    @Test
    fun `a page read in whatever language it held names only the engine`() {
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Translated("Qwen", ChapterTranslationService.AUTO, "en"),
                    ownTranslation = null,
                    targetLanguage = "en",
                    onPickLanguage = {},
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("Translated by Qwen").assertExists()
    }

    @Test
    fun `a chapter with spots left as drawn says how many`() {
        var spots by mutableIntStateOf(2)
        var from by mutableStateOf("ja")
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Translated("Qwen", from, "en", spots),
                    ownTranslation = null,
                    targetLanguage = "en",
                    onPickLanguage = {},
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("Translated from Japanese by Qwen, 2 spots left as drawn").assertExists()
        spots = 1
        from = ChapterTranslationService.AUTO
        compose.onNodeWithText("Translated by Qwen, 1 spot left as drawn").assertExists()
        spots = 0
        compose.onNodeWithText("Translated by Qwen").assertExists()
    }

    @Test
    fun `a chapter Google Cloud answered credits Google Translate beside the other engine`() {
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Translated("${GoogleCloudEngine.NAME} + Claude", "ja", "en"),
                    ownTranslation = null,
                    targetLanguage = "en",
                    onPickLanguage = {},
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("Translated from Japanese by Google Translate + Claude").assertExists()
    }

    @Test
    fun `a chapter the engine failed says why`() {
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = TranslationStatus.Original(
                        TranslationStatus.Reason.ENGINE_FAILED,
                        TranslationResult.ErrorCode.API_KEY_INVALID,
                    ),
                    ownTranslation = null,
                    targetLanguage = "en",
                    onPickLanguage = {},
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                )
            }
        }

        compose.onNodeWithText("Couldn't translate this chapter: the API key was refused").assertExists()
    }

    @Test
    fun `a chapter in the reading language improves its scanlation group from the line`() {
        improvedFrom(TranslationStatus.AsWritten, row = 1) shouldBe
            listOf(ImproveEnglish.Scope.Group("Asura") to true)
    }

    /** One already improved keeps the way to its settings, or it could never be turned off again from the reader. */
    @Test
    fun `an improved chapter still sets its own from the line`() {
        improvedFrom(TranslationStatus.Polished("Claude"), row = 0) shouldBe
            listOf(ImproveEnglish.Scope.Chapter("/c") to true)
    }

    /** What the line's Improve English sets for a chapter at [status], On tapped in its dialog's [row]. */
    private fun improvedFrom(status: TranslationStatus, row: Int): List<Pair<ImproveEnglish.Scope, Boolean?>> {
        val set = mutableListOf<Pair<ImproveEnglish.Scope, Boolean?>>()
        compose.setContent {
            ComposeTestHost {
                ReaderTranslationLine(
                    status = status,
                    ownTranslation = null,
                    targetLanguage = "en",
                    onPickLanguage = {},
                    onShowOriginal = {},
                    onTranslate = {},
                    onRetry = {},
                    improveEnglish = ImproveEnglish.Menu("/c", null, "Asura", null, null),
                    onImproveEnglish = { scope, on -> set += scope to on },
                )
            }
        }

        compose.onNodeWithText("Improve English").performClick()
        compose.onAllNodesWithText("On")[row].performClick()
        return set
    }
}
