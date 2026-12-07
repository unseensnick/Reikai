package reikai.novel.translate.engine

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.merge
import mihon.core.metro.AppCoroutineScope
import reikai.domain.translate.TranslationPreferences
import reikai.translate.mlkit.GeminiNano
import reikai.translate.mlkit.MlKitTranslator
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The engine the settings picked, as the translation service asks for it. */
interface EngineSelection {
    /** The engine picked, or null when none is, or it is not set up. */
    fun selected(): TranslationEngine?

    /** [selected] while translation is switched on, the engine every surface that offers translating asks for. */
    fun inUse(): TranslationEngine? = selected()

    /** The engine that takes over a chapter the picked one fails, or null when none is set up. */
    fun backup(): TranslationEngine? = null

    /** Emits when an engine's model lands, so a chapter shown as its original meanwhile is translated. */
    val modelsReady: Flow<Unit> get() = emptyFlow()

    /**
     * The engine that reads manga pages, always one that [ReadsImages]; null for the phone's own models, and for an
     * engine picked but not set up, which the caller tells apart by the page reader setting.
     */
    fun pageReader(): TranslationEngine? = null

    /**
     * The engine that would charge for translating text, null when none would: the picked one, or its backup, which a
     * failure falls through to with no tap, so either charging makes text ask first.
     */
    fun billingEngine(): TranslationEngine? = listOfNotNull(selected(), backup()).firstOrNull { it.chargesPerUse }

    /** The engine that would charge for manga pages: the page reader, else what [billingEngine] gives. */
    fun mangaBillingEngine(): TranslationEngine? = pageReader()?.takeIf { it.chargesPerUse } ?: billingEngine()

    /** Whether translating manga pages may charge, so a page that could cost is always asked for first. */
    fun mangaPagesCharge(): Boolean = mangaBillingEngine() != null
}

/** Every translation engine, on one HTTP layer, and the one the settings picked. */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationEngines(
    network: () -> NetworkHelper,
    private val preferences: TranslationPreferences,
    mlKit: MlKitTranslator,
    nano: GeminiNano,
    @AppCoroutineScope scope: CoroutineScope,
) : EngineSelection {

    private val onDevice = MlKitEngine(mlKit, preferences, scope).takeIf { mlKit.included }
    private val gemini = GeminiNanoEngine(nano, scope).takeIf { nano.included }

    // Built on first use, since the network stack loads WebView
    private val http by lazy {
        TranslationHttp(
            network().client,
            { preferences.requestDelayMs().get().milliseconds },
            timeout = { preferences.requestTimeoutSeconds().get().seconds },
        )
    }

    val all: List<TranslationEngine> by lazy {
        listOfNotNull(
            onDevice,
            gemini,
            AiEngine(http, preferences),
            ClaudeEngine(http, preferences),
            GoogleFreeEngine(http),
            CustomHttpEngine(http, preferences),
            DeepLEngine(http, preferences),
            GoogleCloudEngine(http, preferences),
            LibreTranslateEngine(http, preferences),
        )
    }

    /**
     * The engines a manga page reader of its own runs, by its [TranslationPreferences.pageReader] value: each with
     * the reader's own model, so pages and text can be read by two models on one provider.
     */
    val pageReaders: Map<String, TranslationEngine> by lazy {
        mapOf(
            TranslationPreferences.PAGE_READER_AI to
                AiEngine(http, preferences, preferences.pageAiPreset(), preferences::pageAiModel),
            TranslationPreferences.PAGE_READER_CLAUDE to ClaudeEngine(http, preferences, preferences.pageClaudeModel()),
        )
    }

    override fun pageReader(): TranslationEngine? = when (val picked = preferences.pageReader().get()) {
        TranslationPreferences.PAGE_READER_PHONE -> null
        TranslationPreferences.PAGE_READER_SAME -> selected()
        else -> pageReaders[picked]?.takeIf { it.isConfigured() }
    }?.takeIf { it is ReadsImages }

    /** [all] but the engines this phone cannot run, as the settings offer them. */
    suspend fun offered(): List<TranslationEngine> = all.filter { it.isAvailable() }

    override val modelsReady: Flow<Unit> = merge(
        onDevice?.modelsReady ?: emptyFlow(),
        gemini?.modelsReady ?: emptyFlow(),
    )

    override fun selected(): TranslationEngine? = configured(preferences.engineId().get())

    // The switch first, so an engine is never built while translation is off
    override fun inUse(): TranslationEngine? = if (preferences.enabled().get()) selected() else null

    override fun backup(): TranslationEngine? = configured(preferences.backupEngineId().get())

    private fun configured(id: Long) = all.firstOrNull { it.id == id }?.takeIf { it.isConfigured() }
}
