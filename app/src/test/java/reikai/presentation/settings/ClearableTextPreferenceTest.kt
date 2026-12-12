package reikai.presentation.settings

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.PreferenceItem
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.presentation.ComposeTestHost
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/**
 * A translation setting (a key, an address, a request template) can be emptied, which puts it back to its own
 * default: Mihon's text dialog refuses an empty value, so a wrong key could never be taken out.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class ClearableTextPreferenceTest(private val secret: Boolean) {

    @get:Rule
    val compose = createComposeRule()

    private val preference = InMemoryPreferenceStore().getString("setting", DEFAULT).apply { set("wrong-key") }

    private fun showAndEmpty(canClear: Boolean) {
        compose.setContent {
            ComposeTestHost {
                PreferenceItem(
                    Preference.PreferenceItem.EditTextPreference(
                        preference = preference,
                        title = TITLE,
                        isSecret = secret,
                        canClear = canClear,
                    ),
                    highlightKey = null,
                    groupTitle = null,
                )
            }
        }
        compose.onNodeWithText(TITLE).performClick()
        compose.onNode(hasSetTextAction()).performTextClearance()
    }

    @Test
    fun `an emptied clearable field goes back to its default`() {
        showAndEmpty(canClear = true)

        compose.onNodeWithText("OK").performClick()

        compose.runOnIdle { preference.get() shouldBe DEFAULT }
    }

    @Test
    fun `a field that cannot be cleared keeps OK off while empty`() {
        showAndEmpty(canClear = false)

        compose.onNodeWithText("OK").assertIsNotEnabled()
    }

    companion object {
        private const val TITLE = "API key"
        private const val DEFAULT = "https://default.example"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "secret={0}")
        fun fields(): List<Array<Any>> = listOf(arrayOf(true), arrayOf(false))
    }
}
