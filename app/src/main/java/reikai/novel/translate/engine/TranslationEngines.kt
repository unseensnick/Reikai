package reikai.novel.translate.engine

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import reikai.domain.translate.TranslationPreferences
import kotlin.time.Duration.Companion.milliseconds

/** The engine the settings picked, as the translation service asks for it. */
fun interface EngineSelection {
    /** The engine picked, or null when none is, or it is not set up. */
    fun selected(): TranslationEngine?
}

/** Every translation engine, on one HTTP layer, and the one the settings picked. */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationEngines(network: () -> NetworkHelper, private val preferences: TranslationPreferences) :
    EngineSelection {

    // Built on first use, since the network stack loads WebView
    val all: List<TranslationEngine> by lazy {
        val http = TranslationHttp(network().client, { preferences.requestDelayMs().get().milliseconds })
        listOf(
            AiEngine(http, preferences),
            DeepLEngine(http, preferences),
            GoogleCloudEngine(http, preferences),
            LibreTranslateEngine(http, preferences),
        )
    }

    override fun selected(): TranslationEngine? =
        all.firstOrNull { it.id == preferences.engineId().get() }?.takeIf { it.isConfigured() }
}
