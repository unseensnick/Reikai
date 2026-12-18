package reikai.presentation.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import eu.kanade.presentation.more.settings.PreferenceItem
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.CustomHttpEngine
import reikai.translate.engine.DeepLEngine
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationHttp
import kotlin.time.Duration

/** A key or a hidden header is edited masked, so the screen and the keyboard never show or learn it. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsTranslationSecretsTest(private val case: Case) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a secret is edited masked, other text as written`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore())
        val engine = case.engine(preferences)
        val screenModel = listingModel()
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides SecretsGraphed(ApplicationProvider.getApplicationContext()),
            ) {
                ComposeTestHost {
                    SettingsTranslationScreen.engineItems(preferences, engine, screenModel)
                        .first { it.title == case.row }
                        .let { PreferenceItem(it, highlightKey = null, groupTitle = null) }
                }
            }
        }

        compose.onNodeWithText(case.row).performClick()
        compose.waitForIdle()

        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            .fetchSemanticsNodes().isNotEmpty() shouldBe case.masked
        // The dialog is open either way, so a field that is not masked is really there
        compose.onAllNodesWithText("Cancel").fetchSemanticsNodes().size shouldBe 1
    }

    class Case(val row: String, val masked: Boolean, val engine: (TranslationPreferences) -> TranslationEngine) {
        override fun toString() = row
    }

    companion object {
        private val http = TranslationHttp(OkHttpClient(), { Duration.ZERO })

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases() = listOf(
            Case("API key", masked = true) { DeepLEngine(http, it) },
            Case("Headers", masked = true) { CustomHttpEngine(http, it) },
            Case("Request", masked = false) { CustomHttpEngine(http, it) },
        ).map { arrayOf<Any>(it) }
    }
}

private class SecretsGraphed(base: Context) :
    ContextWrapper(base),
    GraphProvider<AppGraph> {
    override val graph: AppGraph = mockk(relaxed = true)

    override fun getApplicationContext(): Context = this
}
