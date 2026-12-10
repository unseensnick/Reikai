package reikai.translate.engine

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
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

    /** Emits as an engine's model fetch ends, landed or failed, so a chapter waiting on it is planned again. */
    val modelsChanged: Flow<Unit> get() = emptyFlow()

    /** Lets a model whose download failed be fetched again as a chapter next asks for it. */
    fun retryModels() = Unit

    /**
     * The engine that fills [role] now, or null when none is set up for it. What reads manga pages, the phone or an
     * engine not set up included, is told apart by [reikai.translate.TranslationPlanning.PageReaderSetup] alone.
     */
    fun engine(role: EngineRole): TranslationEngine? = when (role) {
        EngineRole.IMAGE_READER -> null
        EngineRole.TEXT -> selected()
        EngineRole.BACKUP -> backup()
    }

    /**
     * The first engine of [roles] that would charge, null when none would. Every role a translation uses counts, the
     * backup too, since a failure falls through to it with no tap.
     */
    fun billing(roles: Set<EngineRole>): TranslationEngine? = EngineRole.entries.filter { it in roles }
        .firstNotNullOfOrNull { role -> engine(role)?.takeIf { it.chargesPerUse } }
}

/** What an engine does in a translation; declared in the order [EngineSelection.billing] names a charging one. */
enum class EngineRole {
    /** Reads a manga page's image, and translates as it reads unless the phone's detector leads it. */
    IMAGE_READER,
    TEXT,

    /** Takes over a chapter [TEXT] fails. */
    BACKUP,
    ;

    companion object {
        /** A translation of text alone: a novel chapter's. */
        val TEXT_WITH_BACKUP = setOf(TEXT, BACKUP)
    }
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

    override fun engine(role: EngineRole): TranslationEngine? =
        if (role == EngineRole.IMAGE_READER) pageReader() else super.engine(role)

    // Null for the phone and for an engine not set up alike, so nothing but [engine] reads it
    private fun pageReader(): TranslationEngine? = when (val picked = preferences.pageReader().get()) {
        TranslationPreferences.PAGE_READER_PHONE -> null
        TranslationPreferences.PAGE_READER_SAME -> selected()
        else -> pageReaders[picked]?.takeIf { it.isConfigured() }
    }?.takeIf { it is ReadsImages }

    /** [all] but the engines this phone cannot run, as the settings offer them. */
    suspend fun offered(): List<TranslationEngine> = all.filter { it.isAvailable() }

    override val modelsChanged: Flow<Unit> = merge(
        onDevice?.modelsChanged ?: emptyFlow(),
        gemini?.modelsChanged ?: emptyFlow(),
    )

    override fun retryModels() {
        onDevice?.retryModels()
        gemini?.retryModels()
    }

    /**
     * Emits when an engine starts or stops charging, which a key typed into Custom HTTP or Other does with no setting
     * a plan reads changing. Collect off Main: the first read builds the engines.
     */
    val chargeChanges: Flow<Unit> = preferences.changes().onStart { emit(Unit) }
        .map { EngineRole.entries.map { engine(it)?.chargesPerUse } }
        .distinctUntilChanged()
        .drop(1)
        .map {}

    override fun selected(): TranslationEngine? = configured(preferences.engineId().get())

    // The switch first, so an engine is never built while translation is off
    override fun inUse(): TranslationEngine? = if (preferences.enabled().get()) selected() else null

    override fun backup(): TranslationEngine? = configured(preferences.backupEngineId().get())

    private fun configured(id: Long) = all.firstOrNull { it.id == id }?.takeIf { it.isConfigured() }
}
