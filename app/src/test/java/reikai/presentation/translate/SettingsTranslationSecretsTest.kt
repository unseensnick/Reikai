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
import reikai.translate.engine.AiEngine
import reikai.translate.engine.CustomHttpEngine
import reikai.translate.engine.DeepLEngine
import reikai.translate.engine.LibreTranslateEngine
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationHttp
import kotlin.time.Duration

/**
 * A key is never on show, wherever a request may carry one: its row says a key's last four characters, or only that a
 * header, an address or a request is set, and it is edited masked, so the keyboard never learns it.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsTranslationSecretsTest(private val case: Case) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a saved secret is hidden on its row and edited masked, other text as written`() {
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

        compose.onNodeWithText(case.shown).assertExists()
        compose.onNodeWithText(case.row).performClick()
        compose.waitForIdle()

        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))
            .fetchSemanticsNodes().isNotEmpty() shouldBe case.masked
        // The dialog is open either way, so a field that is not masked is really there
        compose.onAllNodesWithText("Cancel").fetchSemanticsNodes().size shouldBe 1
    }

    /** An engine's [row] with a value saved, and what the row then says. */
    class Case(
        val row: String,
        val masked: Boolean,
        val shown: String,
        val engine: (TranslationPreferences) -> TranslationEngine,
    ) {
        override fun toString() = "$row shown as $shown, masked $masked"
    }

    companion object {
        private val http = TranslationHttp(OkHttpClient(), { Duration.ZERO })

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases() = listOf(
            Case("API key", masked = true, shown = "••••wxyz") {
                it.deepLApiKey().set("abcd-1234-wxyz")
                DeepLEngine(http, it)
            },
            Case("Headers", masked = true, shown = "Set") {
                it.customHttpHeaders().set("X-Token: abcd-1234-wxyz")
                CustomHttpEngine(http, it)
            },
            Case("Request", masked = true, shown = "Set") {
                it.customHttpTemplate().set("""{"q": {text}, "pass": "abcd-1234-wxyz"}""")
                CustomHttpEngine(http, it)
            },
            Case("Server address", masked = true, shown = "https://mt.example") {
                it.customHttpUrl().set("https://mt.example/abcd-1234-wxyz/translate")
                CustomHttpEngine(http, it)
            },
            Case("Server address", masked = true, shown = "https://api.openai.com") {
                it.aiBaseUrl("OPENAI").set("https://api.openai.com/abcd-1234-wxyz")
                AiEngine(http, it)
            },
            Case("Server address", masked = false, shown = "https://api.openai.com/v1") {
                it.aiBaseUrl("OPENAI").set("https://api.openai.com/v1")
                AiEngine(http, it)
            },
            Case("Server address", masked = false, shown = "https://libretranslate.com/translate") {
                LibreTranslateEngine(http, it)
            },
            libre("https://libretranslate.com/abcd-1234-wxyz", masked = true, shown = "https://libretranslate.com"),
            libre("", masked = false, shown = "Not set"),
            libre("https://mt.example?api_key=abcd-1234-wxyz", masked = true, shown = "https://mt.example"),
            libre("https://user:abcd-1234-wxyz@mt.example:8443", masked = true, shown = "https://mt.example:8443"),
            libre("https://mt.example/#abcd-1234-wxyz", masked = true, shown = "https://mt.example"),
            libre("user:abcd-1234-wxyz@mt.example", masked = true, shown = "Set"),
            libre("mt.example/v1?api_key=abcd-1234-wxyz", masked = true, shown = "Set"),
            libre("https://mt.example/", masked = false, shown = "https://mt.example"),
            libre("http://192.168.1.20:5000", masked = false, shown = "http://192.168.1.20:5000"),
            Case("Translations in the answer", masked = false, shown = "data.text") {
                it.customHttpPath().set("data.text")
                CustomHttpEngine(http, it)
            },
        ).map { arrayOf<Any>(it) }

        private fun libre(address: String, masked: Boolean, shown: String) = Case("Server address", masked, shown) {
            it.libreTranslateUrl().set(address)
            LibreTranslateEngine(http, it)
        }
    }
}

private class SecretsGraphed(base: Context) :
    ContextWrapper(base),
    GraphProvider<AppGraph> {
    override val graph: AppGraph = mockk(relaxed = true)

    override fun getApplicationContext(): Context = this
}
