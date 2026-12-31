package reikai.presentation.novel.browse

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost
import tachiyomi.presentation.core.components.TextItem

/** A plugin filter's row in the novel filter sheet, for the types that draw no fixed option list. */
@RunWith(RobolectricTestRunner::class)
class NovelFilterItemTest {

    @get:Rule
    val compose = createComposeRule()

    private var sent: JsonElement? = null

    private fun show(schema: String, current: String? = null) = compose.setContent {
        ComposeTestHost {
            NovelFilterItem(
                schema = Json.parseToJsonElement(schema).jsonObject,
                current = current?.let(Json::parseToJsonElement),
                onValueChange = { sent = it },
            )
        }
    }

    @Test
    fun `a value typed into a MultiText filter is added to its list`() {
        show("""{"type":"MultiText","label":"Tags"}""", current = """["isekai"]""")

        compose.onNodeWithText("Tags").performTextInput("magic")
        compose.onNodeWithText("Tags").performImeAction()

        sent.toString() shouldBe """["isekai","magic"]"""
    }

    /** A text field keeps its own text, so Reset has to start it afresh. */
    @Test
    fun `Reset empties a text filter that was typed into`() {
        val filters = Json.parseToJsonElement("""{"q":{"type":"Text","label":"Author","value":""}}""").jsonObject
        var values by mutableStateOf(emptyMap<String, JsonElement>())
        var resets by mutableStateOf(0)
        compose.setContent {
            ComposeTestHost {
                NovelSourceFilterSheet(
                    filters = filters,
                    values = values,
                    onValueChange = { key, value -> values = values + (key to value) },
                    onApply = {},
                    onReset = {
                        values = emptyMap()
                        resets++
                    },
                    onDismiss = {},
                    resets = resets,
                )
            }
        }
        compose.onNodeWithText("Author").performTextInput("Sanderson")
        compose.waitForIdle()
        values["q"].toString() shouldBe "\"Sanderson\""

        compose.onNodeWithText("Reset").performClick()

        compose.onNodeWithText("Sanderson").assertDoesNotExist()
    }

    /** The field brings its text back after a rotation, but what it edits may have been read afresh by then. */
    @Test
    fun `text brought back after a rotation is reported again`() {
        val restoration = StateRestorationTester(compose)
        var typed: String? = null
        restoration.setContent { ComposeTestHost { TextItem("Server", initialValue = "") { typed = it } } }
        compose.onNodeWithText("Server").performTextInput("home.lan")
        compose.waitForIdle()
        typed = null

        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()

        typed shouldBe "home.lan"
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun `suggestions that arrive after typing show, and picking one adds it to the list`() {
        var typed = ""
        var suggestions by mutableStateOf(emptyList<String>())
        compose.setContent {
            ComposeTestHost {
                NovelFilterItem(
                    schema = Json.parseToJsonElement("""{"type":"MultiText","label":"Tags"}""").jsonObject,
                    current = null,
                    onValueChange = { sent = it },
                    suggestions = suggestions,
                    onQuery = { typed = it },
                )
            }
        }

        compose.onNodeWithText("Tags").performTextInput("harr")
        // Settle the typed frame first, so the answer lands in a later one, as a lookup's does.
        compose.waitForIdle()
        typed shouldBe "harr"
        // The plugin's answer, which need not contain the typed text.
        suggestions = listOf("Harry Potter - J. K. Rowling", "Hermione Granger")
        // The field filters its list on Dispatchers.Default, which the test clock cannot wait for.
        compose.waitUntilExactlyOneExists(hasText("Hermione Granger"))
        compose.onNodeWithText("Hermione Granger").performClick()

        sent.toString() shouldBe """["Hermione Granger"]"""
    }

    @Test
    fun `the sheet looks up suggestions only for a filter the plugin marks autocomplete`() {
        val asked = mutableListOf<String>()
        compose.setContent {
            ComposeTestHost {
                NovelSourceFilterSheet(
                    filters = Json.parseToJsonElement(
                        """{"fandoms":{"type":"MultiText","label":"Fandoms","value":[],"autocomplete":true},
                           |"words":{"type":"MultiText","label":"Words","value":[]}}
                        """.trimMargin(),
                    ).jsonObject,
                    values = emptyMap(),
                    onValueChange = { _, _ -> },
                    onApply = {},
                    onReset = {},
                    onDismiss = {},
                    onSuggestionQuery = { key, text -> asked += "$key:$text" },
                )
            }
        }

        compose.onNodeWithText("Fandoms").performTextInput("harr")
        compose.onNodeWithText("Words").performTextInput("long")

        asked shouldBe listOf("fandoms:harr")
    }

    @Test
    fun `a filter of a type this version cannot draw shows as unsupported`() {
        show("""{"type":"Slider","label":"Rating"}""")

        compose.onNodeWithText("Not supported in this app version").assertIsDisplayed()
    }
}
