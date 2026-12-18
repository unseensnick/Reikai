package reikai.presentation.translate

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.ParameterizedRobolectricTestRunner.Parameters
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.presentation.ComposeTestHost
import reikai.translate.ChapterKey
import reikai.translate.HoldReason

/** A held chapter's row says what it waits on, and offers what the user can do about it. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class TranslationQueueRowTest(
    private val reason: HoldReason,
    private val line: String,
    private val action: String?,
    private val tapped: String?,
) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a held row says why and its action reaches the right place`() {
        val chapter = ChapterKey(StoredType.MANGA, 11)
        val calls = mutableListOf<String>()
        compose.setContent {
            ComposeTestHost {
                TranslationQueueContent(
                    TranslationQueueState(
                        listOf(
                            WaitingSeries(
                                EntryId.Manga(1),
                                "A",
                                listOf(WaitingChapter(chapter, "One", QueueRowStatus.Held(reason))),
                            ),
                        ),
                    ),
                    onRemove = {},
                    onRetry = {},
                    onPause = {},
                    onResume = {},
                    onClear = {},
                    onClose = {},
                    onAgree = { calls += "agree $it" },
                    onOpenSettings = { calls += "settings" },
                )
            }
        }

        compose.onNodeWithText(line).assertExists()
        action?.let { compose.onNodeWithText(it).performClick() }

        calls.singleOrNull() shouldBe tapped?.replace("{chapter}", chapter.toString())
    }

    companion object {
        @JvmStatic
        @Parameters(name = "{0}")
        fun cases() = listOf(
            arrayOf<Any?>(HoldReason.OFF, "Waiting until translation is on", "Settings", "settings"),
            arrayOf<Any?>(HoldReason.SETUP, "Pick a translation engine in settings", "Settings", "settings"),
            arrayOf<Any?>(HoldReason.CHARGES, "Waiting for you to agree to the charge", "Translate", "agree {chapter}"),
            arrayOf<Any?>(HoldReason.MODELS, "Waiting for its models to download", null, null),
        )
    }
}
