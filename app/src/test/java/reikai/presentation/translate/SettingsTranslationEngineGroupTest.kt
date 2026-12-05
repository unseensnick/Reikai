package reikai.presentation.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.TranslationPreferences
import reikai.novel.translate.engine.AiEngine
import reikai.novel.translate.engine.ClaudeEngine
import reikai.novel.translate.engine.CustomHttpEngine
import reikai.novel.translate.engine.DeepLEngine
import reikai.novel.translate.engine.GoogleCloudEngine
import reikai.novel.translate.engine.GoogleFreeEngine
import reikai.novel.translate.engine.LibreTranslateEngine
import reikai.novel.translate.engine.MlKitEngine
import reikai.novel.translate.engine.TranslationEngine
import reikai.novel.translate.engine.TranslationHttp
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import kotlin.time.Duration

/** Settings > Translation shows the picked engine's own settings, then a test. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsTranslationEngineGroupTest(private val case: Case) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `an engine's group holds its own settings and a test`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { aiPreset().set(case.preset) }

        engineRows(compose, preferences, case.engine(preferences)) shouldBe case.rows
    }

    class Case(
        private val name: String,
        val rows: List<String>,
        val preset: String = "OPENAI",
        val engine: (TranslationPreferences) -> TranslationEngine,
    ) {
        override fun toString() = name
    }

    companion object {
        private val http = TranslationHttp(OkHttpClient(), { Duration.ZERO })
        private val prompts = listOf("Prompt", "Saved prompts", "Earlier paragraphs sent along")
        private const val TEST = "Test engine"
        private const val PICK = "Choose from the server's models"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases() = listOf(
            Case("AI with a key", listOf("Provider", "Server address", "API key", "Model", PICK) + prompts + TEST) {
                AiEngine(http, it)
            },
            Case(
                "AI on a server needing no key",
                listOf("Provider", "Server address", "Model", PICK) + prompts + TEST,
                preset = "OLLAMA",
            ) { AiEngine(http, it) },
            Case("Claude", listOf("API key", "Model", PICK) + prompts + TEST) { ClaudeEngine(http, it) },
            Case(
                "Google free",
                listOf(
                    "Uses Google Translate on the web, with no key. Google may slow or stop it without notice.",
                    TEST,
                ),
            ) { GoogleFreeEngine(http) },
            Case(
                "Custom HTTP",
                listOf("Server address", "API key", "Method", "Headers", "Request", "Translations in the answer", TEST),
            ) { CustomHttpEngine(http, it) },
            Case("DeepL", listOf("API key", TEST)) { DeepLEngine(http, it) },
            Case("Google Cloud", listOf("API key", TEST)) { GoogleCloudEngine(http, it) },
            Case("LibreTranslate", listOf("Server address", "API key", TEST)) { LibreTranslateEngine(http, it) },
            Case(
                "ML Kit",
                listOf(
                    "Language models",
                    "Download language models on Wi-Fi only",
                    "ML Kit translates on your device. Google receives usage data about it.",
                    TEST,
                ),
            ) { MlKitEngine(mockk(relaxed = true), it, CoroutineScope(Dispatchers.Unconfined)) },
        ).map { arrayOf<Any>(it) }

        /** The rows [engine] shows, read once the screen settles after [after]. */
        fun engineRows(
            compose: ComposeContentTestRule,
            preferences: TranslationPreferences,
            engine: TranslationEngine = AiEngine(http, preferences),
            after: () -> Unit = {},
        ): List<String> {
            val context = Graphed(ApplicationProvider.getApplicationContext())
            var shown = emptyList<String>()
            compose.setContent {
                CompositionLocalProvider(LocalContext provides context) {
                    ComposeTestHost {
                        Rows({
                            SettingsTranslationScreen.engineItems(preferences, engine)
                                .filter { it.visible }
                                .map { it.title }
                        }) { shown = it }.Content()
                    }
                }
            }
            compose.waitForIdle()
            after()
            compose.waitForIdle()
            return shown
        }
    }

    private class Graphed(base: Context) :
        ContextWrapper(base),
        GraphProvider<AppGraph> {
        override val graph: AppGraph = mockk(relaxed = true)

        override fun getApplicationContext(): Context = this
    }

    private class Rows(val rows: @Composable () -> List<String>, val read: (List<String>) -> Unit) {
        @Composable
        fun Content() {
            read(rows())
        }
    }
}

/** The AI engine's settings are its provider's own, read again as the provider changes. */
@RunWith(RobolectricTestRunner::class)
class SettingsTranslationProviderSwitchTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `switching provider shows that provider's own settings`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore())

        val rows = SettingsTranslationEngineGroupTest.engineRows(compose, preferences) {
            preferences.aiPreset().set("OLLAMA")
        }

        rows shouldBe listOf(
            "Provider",
            "Server address",
            "Model",
            "Choose from the server's models",
            "Prompt",
            "Saved prompts",
            "Earlier paragraphs sent along",
            "Test engine",
        )
    }
}
