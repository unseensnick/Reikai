package reikai.presentation.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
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
import reikai.novel.translate.engine.DeepLEngine
import reikai.novel.translate.engine.GoogleCloudEngine
import reikai.novel.translate.engine.LibreTranslateEngine
import reikai.novel.translate.engine.MlKitEngine
import reikai.novel.translate.engine.TranslationEngine
import reikai.novel.translate.engine.TranslationHttp
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import kotlin.time.Duration

/** Settings > Translation shows each engine's own settings, then a test, under the engine's name. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsTranslationEngineGroupTest(private val case: Case) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `an engine's group holds its own settings and a test`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { aiPreset().set(case.preset) }
        val engine = case.engine(preferences)
        val context = Graphed(ApplicationProvider.getApplicationContext())
        var shown: Pair<String?, List<String>>? = null
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                ComposeTestHost {
                    Group({
                        val group = SettingsTranslationScreen.engineGroup(preferences, engine)
                        group.title to group.preferenceItems.filter { it.visible }.map { it.title }
                    }) { shown = it }.Content()
                }
            }
        }
        compose.waitForIdle()

        shown shouldBe (case.title to case.rows)
    }

    internal class Graphed(base: Context) :
        ContextWrapper(base),
        GraphProvider<AppGraph> {
        override val graph: AppGraph = mockk(relaxed = true)

        override fun getApplicationContext(): Context = this
    }

    internal class Group(
        val rows: @Composable () -> Pair<String?, List<String>>,
        val read: (Pair<String?, List<String>>) -> Unit,
    ) {
        @Composable
        fun Content() {
            read(rows())
        }
    }

    class Case(
        private val name: String,
        val title: String,
        val rows: List<String>,
        val preset: String = "OPENAI",
        val engine: (TranslationPreferences) -> TranslationEngine,
    ) {
        override fun toString() = name
    }

    companion object {
        internal val http = TranslationHttp(OkHttpClient(), { Duration.ZERO })
        private const val AI = "AI model (OpenAI-compatible)"
        private val prompts = listOf("Prompt", "Saved prompts")

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases() = listOf(
            Case("AI with a key", AI, listOf("Provider", "Server address", "API key", "Model") + prompts + TEST) {
                AiEngine(http, it)
            },
            Case(
                "AI on a server needing no key",
                AI,
                listOf("Provider", "Server address", "Model") + prompts + TEST,
                preset = "OLLAMA",
            ) { AiEngine(http, it) },
            Case("DeepL", "DeepL", listOf("API key", TEST)) { DeepLEngine(http, it) },
            Case("Google Cloud", "Google Cloud Translation", listOf("API key", TEST)) { GoogleCloudEngine(http, it) },
            Case("LibreTranslate", "LibreTranslate", listOf("Server address", "API key", TEST)) {
                LibreTranslateEngine(http, it)
            },
            Case(
                "ML Kit",
                "ML Kit",
                listOf(
                    "Language models",
                    "Download language models on Wi-Fi only",
                    "ML Kit translates on your device. Google receives usage data about it.",
                    TEST,
                ),
            ) { MlKitEngine(mockk(relaxed = true), it, CoroutineScope(Dispatchers.Unconfined)) },
        ).map { arrayOf<Any>(it) }

        private const val TEST = "Test engine"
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
        val engine = AiEngine(SettingsTranslationEngineGroupTest.http, preferences)
        val context = SettingsTranslationEngineGroupTest.Graphed(ApplicationProvider.getApplicationContext())
        var shown = emptyList<String>()
        compose.setContent {
            CompositionLocalProvider(LocalContext provides context) {
                ComposeTestHost {
                    SettingsTranslationEngineGroupTest.Group({
                        null to
                            SettingsTranslationScreen.engineGroup(preferences, engine).preferenceItems.map { it.title }
                    }) { shown = it.second }.Content()
                }
            }
        }
        compose.waitForIdle()

        preferences.aiPreset().set("OLLAMA")
        compose.waitForIdle()

        shown shouldBe listOf("Provider", "Server address", "Model") + listOf("Prompt", "Saved prompts", "Test engine")
    }
}
