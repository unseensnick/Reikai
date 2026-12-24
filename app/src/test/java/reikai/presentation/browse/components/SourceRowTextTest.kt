package reikai.presentation.browse.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import eu.kanade.presentation.browse.SourceLatestButton
import eu.kanade.presentation.browse.SourcePinButton
import io.kotest.matchers.shouldBe
import mihon.domain.extension.model.ContentWarning
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import reikai.domain.library.ContentType
import reikai.domain.source.SourceLatestButtonStyle
import reikai.presentation.ComposeTestHost
import reikai.presentation.components.ContentTypeBadge

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "es-w393dp-h640dp-xhdpi")
class SourceRowTextTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `badges take no width from a source's name`() {
        compose.setContent {
            ComposeTestHost {
                Column {
                    NovelSourceRow(name = PLAIN, iconUrl = null, subtitle = "Español", action = { Actions() })
                    NovelSourceRow(
                        name = BADGED,
                        iconUrl = null,
                        subtitle = "Español",
                        badge = {
                            ContentTypeBadge(ContentType.MANGA)
                            ContentWarningBadge(ContentWarning.MIXED)
                        },
                        action = { Actions() },
                    )
                }
            }
        }

        nameWidth(BADGED) shouldBe nameWidth(PLAIN)
    }

    @Test
    fun `the Latest icon is labelled and opens Latest`() {
        var opened = false
        compose.setContent {
            ComposeTestHost { SourceLatestButton(SourceLatestButtonStyle.ICON, onClick = { opened = true }) }
        }

        compose.onNodeWithContentDescription("Recientes").performClick()

        opened shouldBe true
    }

    @Test
    fun `the Latest icon sits close to the pin and each still takes its own tap`() {
        val taps = mutableListOf<String>()
        compose.setContent {
            ComposeTestHost {
                Row {
                    SourceLatestButton(SourceLatestButtonStyle.ICON, onClick = { taps += "latest" })
                    SourcePinButton(isPinned = false, onClick = { taps += "pin" })
                }
            }
        }
        val latest = compose.onNodeWithContentDescription("Recientes")
        val pin = compose.onNodeWithContentDescription("Anclar")

        latest.performClick()
        pin.performClick()

        taps shouldBe listOf("latest", "pin")
        pin.getUnclippedBoundsInRoot().left - latest.getUnclippedBoundsInRoot().left shouldBe 40.dp
    }

    @Composable
    private fun Actions() {
        SourceLatestButton(SourceLatestButtonStyle.TEXT, onClick = {})
        SourcePinButton(isPinned = false, onClick = {})
    }

    // Unmerged: the clickable row merges its children, and would answer with its own width.
    private fun nameWidth(name: String) =
        compose.onNodeWithText(name, useUnmergedTree = true).getUnclippedBoundsInRoot().width

    private companion object {
        // Same letters, so the same width when nothing is cut.
        const val PLAIN = "Example Name AB"
        const val BADGED = "Example Name BA"
    }
}
