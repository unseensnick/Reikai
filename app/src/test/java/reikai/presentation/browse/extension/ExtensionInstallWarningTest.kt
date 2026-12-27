package reikai.presentation.browse.extension

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import eu.kanade.presentation.browse.ExtensionItem
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionUiModel
import io.kotest.matchers.shouldBe
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.presentation.ComposeTestHost

@RunWith(ParameterizedRobolectricTestRunner::class)
class ExtensionInstallWarningTest(
    private val kind: Extension.Kind,
    private val version: Double,
    private val supported: Boolean,
) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `only supported listings can start an install from a row or its action`() {
        val extension = Extension.Available(
            name = "Example",
            pkgName = "app.example",
            versionName = "$version.1",
            versionCode = 1,
            libVersion = version,
            lang = "en",
            contentWarning = ContentWarning.SAFE,
            kind = kind,
            sources = emptyList(),
            apkUrl = "",
            iconUrl = "",
            store = ExtensionStore("", "", "", "", ExtensionStore.Contact("", null), false, null, null),
        )
        var installs = 0
        compose.setContent {
            ComposeTestHost {
                ExtensionItem(
                    item = ExtensionUiModel.Item(extension, InstallStep.Idle),
                    onClickItem = { installs++ },
                    onLongClickItem = { installs++ },
                    onClickItemCancel = {},
                    onClickItemError = {},
                    onClickItemAction = { installs++ },
                    onClickItemSecondaryAction = {},
                    showsLanguage = false,
                    updateVersion = null,
                )
            }
        }

        compose.onNodeWithText("Example").performClick()
        if (supported) {
            compose.onNodeWithContentDescription("Install").performClick()
            installs shouldBe 2
            return
        }
        compose.onNodeWithText("Unsupported extension").assertExists()
        compose.onNodeWithText("OK").performClick()
        compose.onNodeWithText("Example").performTouchInput { longClick() }
        compose.onNodeWithText("Unsupported extension").assertExists()
        compose.onNodeWithText("OK").performClick()
        compose.onNodeWithContentDescription("Unsupported extension").performClick()
        compose.onNodeWithText("Unsupported extension").assertExists()
        installs shouldBe 0
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} {1}")
        fun cases(): List<Array<Any>> = listOf(
            arrayOf(Extension.Kind.MANGA, 1.5, false),
            arrayOf(Extension.Kind.TACHIYOMI_NOVEL, 1.5, false),
            arrayOf(Extension.Kind.IREADER, 1.4, false),
            arrayOf(Extension.Kind.MANGA, 1.4, true),
            arrayOf(Extension.Kind.TACHIYOMI_NOVEL, 1.4, true),
            arrayOf(Extension.Kind.MANGA, 1.6, true),
            arrayOf(Extension.Kind.IREADER, 2.0, true),
        )
    }
}
