package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import okhttp3.OkHttpClient
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.AiEngine
import reikai.translate.engine.ClaudeEngine
import reikai.translate.engine.CustomHttpEngine
import reikai.translate.engine.DeepLEngine
import reikai.translate.engine.GoogleCloudEngine
import reikai.translate.engine.GoogleFreeEngine
import reikai.translate.engine.LibreTranslateEngine
import reikai.translate.engine.MlKitEngine
import reikai.translate.engine.TranslationHttp
import tachiyomi.i18n.MR
import kotlin.time.Duration

/** What the engine list says using each engine takes, before any ask says what it costs. */
class EngineCueTest {

    private val http = TranslationHttp(OkHttpClient(), { Duration.ZERO })
    private val prefs = TranslationPreferences(EmittingPreferenceStore())

    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        "ML Kit, device",
        "Google free, free",
        "DeepL, key",
        "Google Cloud, key",
        "Claude, key",
        "AI, server",
        "Custom HTTP, server",
        "LibreTranslate, server",
    )
    fun `each engine names what using it takes`(engine: String, cue: String) {
        val built = when (engine) {
            "ML Kit" -> MlKitEngine(mockk(relaxed = true), prefs, CoroutineScope(Dispatchers.Unconfined))
            "Google free" -> GoogleFreeEngine(http)
            "DeepL" -> DeepLEngine(http, prefs)
            "Google Cloud" -> GoogleCloudEngine(http, prefs)
            "Claude" -> ClaudeEngine(http, prefs)
            "AI" -> AiEngine(http, prefs)
            "Custom HTTP" -> CustomHttpEngine(http, prefs)
            else -> LibreTranslateEngine(http, prefs)
        }

        engineCue(built) shouldBe mapOf(
            "device" to MR.strings.translation_engine_cue_device,
            "free" to MR.strings.translation_engine_cue_free,
            "key" to MR.strings.translation_engine_cue_key,
            "server" to MR.strings.translation_engine_cue_server,
        ).getValue(cue)
    }
}
