@file:OptIn(EngineTransport::class)

package reikai.presentation.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import eu.kanade.presentation.more.settings.Preference
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.PaidRequests
import reikai.translate.engine.AiEngine
import reikai.translate.engine.ClaudeEngine
import reikai.translate.engine.CustomHttpEngine
import reikai.translate.engine.DeepLEngine
import reikai.translate.engine.EngineSetting
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.GoogleCloudEngine
import reikai.translate.engine.GoogleFreeEngine
import reikai.translate.engine.LibreTranslateEngine
import reikai.translate.engine.MlKitEngine
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationHttp
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.util.mockIoDispatcher
import kotlin.time.Duration
import tachiyomi.core.common.preference.Preference as TachiPreference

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
        private const val CHUNK = "Paragraphs per request for this engine"
        private val prompts = listOf(
            CHUNK,
            "Earlier paragraphs for this engine",
            "Prompt",
            "Tone",
            "Kind of text",
            "Preserve the original style",
            "Improve English",
            "Saved prompts",
            "Earlier paragraphs sent along",
        )
        private const val TEST = "Test engine"

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases() = listOf(
            Case("AI with a key", listOf("Provider", "Server address", "API key", "Model") + prompts + TEST) {
                AiEngine(http, it)
            },
            Case(
                "AI on a server needing no key",
                listOf("Provider", "Server address", "Model", "Thinking") + prompts + TEST,
                preset = "OLLAMA",
            ) { AiEngine(http, it) },
            Case("Claude", listOf("API key", "Model") + prompts + TEST) { ClaudeEngine(http, it) },
            Case(
                "Google free",
                listOf(
                    "Not a Google service for apps, and may stop working",
                    CHUNK,
                    TEST,
                ),
            ) { GoogleFreeEngine(http) },
            Case(
                "Custom HTTP",
                listOf(
                    "Server address",
                    "API key",
                    "Charges per use",
                    "Method",
                    "Headers",
                    "Request",
                    "Translations in the answer",
                    CHUNK,
                    TEST,
                ),
            ) { CustomHttpEngine(http, it) },
            Case("DeepL", listOf("API key", CHUNK, TEST)) { DeepLEngine(http, it) },
            Case("Google Cloud", listOf("API key", CHUNK, TEST)) { GoogleCloudEngine(http, it) },
            Case("LibreTranslate", listOf("Server address", "API key", CHUNK, TEST)) { LibreTranslateEngine(http, it) },
            Case(
                "ML Kit",
                listOf(
                    "Language models",
                    "Translates on this device and sends Google usage data",
                    CHUNK,
                    TEST,
                ),
            ) { MlKitEngine(mockk(relaxed = true), it, CoroutineScope(Dispatchers.Unconfined)) },
        ).map { arrayOf<Any>(it) }

        /** The rows [engine] shows, read once the screen settles after [after]. */
        fun engineRows(
            compose: ComposeContentTestRule,
            preferences: TranslationPreferences,
            engine: TranslationEngine = AiEngine(http, preferences),
            shown: (Preference.PreferenceItem<*, *>) -> Boolean = { true },
            after: () -> Unit = {},
        ): List<String> {
            val context = Graphed(ApplicationProvider.getApplicationContext())
            val screenModel = listingModel()
            var titles = emptyList<String>()
            compose.setContent {
                CompositionLocalProvider(LocalContext provides context) {
                    ComposeTestHost {
                        Rows({
                            SettingsTranslationScreen.engineItems(preferences, engine, screenModel)
                                .filter { it.visible && shown(it) }
                                .map { it.title }
                        }) { titles = it }.Content()
                    }
                }
            }
            compose.waitForIdle()
            after()
            compose.waitForIdle()
            return titles
        }
    }

    private class Graphed(base: Context) :
        ContextWrapper(base),
        GraphProvider<AppGraph> {
        // The real request path, so a test tap reaches the engine as a tap does
        override val graph: AppGraph = mockk(relaxed = true) { every { paidRequests } returns PaidRequests() }

        override fun getApplicationContext(): Context = this
    }

    private class Rows(val rows: @Composable () -> List<String>, val read: (List<String>) -> Unit) {
        @Composable
        fun Content() {
            read(rows())
        }
    }
}

/**
 * A service the user said charges keeps the switch that says so, or it could never be turned off again; one the rule
 * finds a credential for has none, since it charges whatever the switch says.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsTranslationChargesRowTest(private val engine: String, private val key: String, private val on: Boolean) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `Charges per use is a switch until a credential is found, whatever it says`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply {
            aiPreset().set("CUSTOM")
            aiApiKey("CUSTOM").set(key)
            aiCharges("CUSTOM").set(on)
            customHttpApiKey().set(key)
            customHttpCharges().set(on)
        }
        val http = TranslationHttp(OkHttpClient(), { Duration.ZERO })
        val built = if (engine == "AI") AiEngine(http, preferences) else CustomHttpEngine(http, preferences)

        var isSwitch: Boolean? = null
        val rows = SettingsTranslationEngineGroupTest.engineRows(compose, preferences, built, {
            if (it.title == "Charges per use") isSwitch = it is Preference.PreferenceItem.SwitchPreference
            true
        })

        (("Charges per use" in rows) to isSwitch) shouldBe (true to key.isEmpty())
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}, key \"{1}\", switched on {2}")
        fun cases() = listOf("AI", "Custom HTTP").flatMap { engine ->
            listOf(arrayOf<Any>(engine, "", false), arrayOf<Any>(engine, "", true), arrayOf<Any>(engine, "k", false))
        }
    }
}

/** An engine's test runs by itself once its key changes, but never on an engine that charges: only a tap spends. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsTranslationTestRowTest(private val charges: Boolean, private val asked: Int) {

    @get:Rule
    val compose = createComposeRule()

    @Before
    fun runIoInPlace() = mockIoDispatcher(UnconfinedTestDispatcher())

    @After
    fun restoreIo() = unmockkStatic(Dispatchers::class)

    private class Engine(override val chargesPerUse: Boolean, private val key: TachiPreference<String>) :
        TranslationEngine {
        override val id = 9L
        override val name = "Engine"
        override val requiresApiKey = true
        override val tags = TagHandling.AS_WRITTEN
        var requests = 0
        override fun settings() = listOf(EngineSetting.Key(key))
        override val isOffline = false
        override fun isConfigured() = true
        override suspend fun translate(request: TranslationRequest): TranslationResult {
            requests++
            return TranslationResult.Success(request.texts)
        }
    }

    @Test
    fun `a new key is tried by itself only on an engine that charges nothing`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore())
        val engine = Engine(charges, preferences.customHttpApiKey())

        val _ = SettingsTranslationEngineGroupTest.engineRows(compose, preferences, engine) {
            preferences.customHttpApiKey().set("new key")
        }

        engine.requests shouldBe asked
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "charges {0}: asked {1}")
        fun cases() = listOf(arrayOf<Any>(false, 1), arrayOf<Any>(true, 0))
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
            "Thinking",
            "Paragraphs per request for this engine",
            "Earlier paragraphs for this engine",
            "Prompt",
            "Tone",
            "Kind of text",
            "Preserve the original style",
            "Improve English",
            "Saved prompts",
            "Earlier paragraphs sent along",
            "Test engine",
        )
    }
}
