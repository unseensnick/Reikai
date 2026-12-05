package reikai.novel.translate.engine

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import mihon.core.metro.AppCoroutineScope
import reikai.domain.translate.TranslationPreferences
import reikai.translate.mlkit.MlKitTranslator
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The engine the settings picked, as the translation service asks for it. */
interface EngineSelection {
    /** The engine picked, or null when none is, or it is not set up. */
    fun selected(): TranslationEngine?

    /** The engine that takes over a chapter the picked one fails, or null when none is set up. */
    fun backup(): TranslationEngine? = null

    /** Emits when an engine's model lands, so a chapter shown as its original meanwhile is translated. */
    val modelsReady: Flow<Unit> get() = emptyFlow()
}

/** Every translation engine, on one HTTP layer, and the one the settings picked. */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationEngines(
    network: () -> NetworkHelper,
    private val preferences: TranslationPreferences,
    mlKit: MlKitTranslator,
    @AppCoroutineScope scope: CoroutineScope,
) : EngineSelection {

    private val onDevice = MlKitEngine(mlKit, preferences, scope).takeIf { mlKit.included }

    // Built on first use, since the network stack loads WebView
    val all: List<TranslationEngine> by lazy {
        val http = TranslationHttp(
            network().client,
            { preferences.requestDelayMs().get().milliseconds },
            timeout = { preferences.requestTimeoutSeconds().get().seconds },
        )
        listOfNotNull(
            onDevice,
            AiEngine(http, preferences),
            ClaudeEngine(http, preferences),
            GoogleFreeEngine(http),
            CustomHttpEngine(http, preferences),
            DeepLEngine(http, preferences),
            GoogleCloudEngine(http, preferences),
            LibreTranslateEngine(http, preferences),
        )
    }

    override val modelsReady: Flow<Unit> = onDevice?.modelsReady ?: emptyFlow()

    override fun selected(): TranslationEngine? = configured(preferences.engineId().get())

    override fun backup(): TranslationEngine? = configured(preferences.backupEngineId().get())

    private fun configured(id: Long) = all.firstOrNull { it.id == id }?.takeIf { it.isConfigured() }
}
