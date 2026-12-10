package reikai.presentation.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import eu.kanade.presentation.more.settings.PreferenceItem
import io.mockk.mockk
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.EngineSetting
import reikai.translate.engine.ListedModel
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult

/** A server that refuses to list its models says why in plain words first, as Test engine does. */
@RunWith(RobolectricTestRunner::class)
class SettingsTranslationModelListTest {

    @get:Rule
    val compose = createComposeRule()

    private class Refusing(private val preferences: TranslationPreferences) : TranslationEngine {
        override val id = 60L
        override val name = "Server"
        override val requiresApiKey = true
        override val isOffline = false
        override val tags = TagHandling.AS_WRITTEN
        override val listsModels = true
        override fun settings() = listOf(EngineSetting.Model(preferences.aiModel("OPENAI"), "m"))
        override suspend fun models(): List<ListedModel> =
            throw TranslationFailure("HTTP 401: bad key", TranslationResult.ErrorCode.API_KEY_INVALID)
        override suspend fun translate(request: TranslationRequest) = TranslationResult.Success(request.texts)
    }

    @Test
    fun `a refused model list names the reason, then the server's own words`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore())
        compose.setContent {
            CompositionLocalProvider(LocalContext provides ListGraphed(ApplicationProvider.getApplicationContext())) {
                ComposeTestHost {
                    SettingsTranslationScreen.engineItems(preferences, Refusing(preferences))
                        .first { it.title == "Model" }
                        .let { PreferenceItem(it, highlightKey = null, groupTitle = null) }
                }
            }
        }

        compose.onNodeWithText("Model").performClick()
        compose.waitUntil {
            compose.onAllNodes(hasText("Couldn't", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithText("Couldn't list the models: the API key was refused\nHTTP 401: bad key").assertExists()
    }
}

private class ListGraphed(base: Context) :
    ContextWrapper(base),
    GraphProvider<AppGraph> {
    override val graph: AppGraph = mockk(relaxed = true)

    override fun getApplicationContext(): Context = this
}
