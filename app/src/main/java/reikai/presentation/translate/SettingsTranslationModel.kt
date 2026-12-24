package reikai.presentation.translate

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import reikai.domain.library.StoredType
import reikai.translate.QueueSubject
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.TranslationQueue
import reikai.translate.engine.EngineRole
import reikai.translate.engine.ListedModel
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationEngines
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.engine.wordsOf
import tachiyomi.core.common.util.lang.launchUI
import tachiyomi.core.common.util.lang.withIOContext

/** What Settings, Translation shows that the setup decides, as any setting changes. */
@Immutable
data class TranslationSetupFacts(
    /** Whether Translate titles would charge: it asks the picked engine alone, never the backup. */
    val titlesCharge: Boolean = false,
    /** By content type, whether a download of it would charge, by the engines that type's own queue reads with. */
    val downloadsCharge: Map<StoredType, Boolean> = emptyMap(),
    val paced: Boolean = false,
    val pageReader: PageReaderSetup = PageReaderSetup.Phone,
)

/**
 * Where the model picker stands: closed, or open for the setting [Open.key] names, asking its engine or with its
 * answer. Keyed by the setting, since the text engine and the page reader may be one engine type with one id, each
 * with its own model setting.
 */
@Immutable
sealed interface ModelListing {
    data object Closed : ModelListing

    sealed interface Open : ModelListing {
        val key: String
    }

    data class Loading(override val key: String) : Open

    data class Listed(override val key: String, val models: List<ListedModel>) : Open

    /** The engine's refusal: [code] for the plain words, then its own [message]. */
    data class Failed(override val key: String, val code: ErrorCode, val message: String) : Open
}

/** Which of Settings, Translation's rows show, and which carry the note that nothing automatic spends. */
@Immutable
data class TranslationRowsShown(
    val pageGroup: Boolean,
    val pageBubbles: Boolean,
    val paced: Boolean,
    val titlesNote: Boolean,
    val downloadsNote: Boolean,
)

/**
 * The rows [facts] decide, with [novels] and [manga] what Show leaves in. The manga page settings show whenever manga
 * does, since a manga switched on by hand uses them with the type's default off.
 */
internal fun translationRowsShown(novels: Boolean, manga: Boolean, facts: TranslationSetupFacts) = TranslationRowsShown(
    pageGroup = manga,
    pageBubbles = manga && facts.pageReader is PageReaderSetup.Engine,
    paced = facts.paced,
    titlesNote = facts.titlesCharge,
    downloadsNote = (novels && facts.downloadsCharge[StoredType.NOVELS] == true) ||
        (manga && facts.downloadsCharge[StoredType.MANGA] == true),
)

/**
 * Settings, Translation's live facts, worked out here rather than in composition: the setup's charges by each queue
 * subject's own roles, and the engines offered, built off the main thread since the first build loads the network
 * stack. Settings search composes the screen without it, so indexing lists no engines and restores no queue.
 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class SettingsTranslationModel(
    planning: TranslationPlanning,
    engines: TranslationEngines,
    subjects: List<QueueSubject>,
    queue: TranslationQueue,
) : ViewModel() {

    val facts: StateFlow<TranslationSetupFacts> = planning.setup.map { global ->
        TranslationSetupFacts(
            titlesCharge = global.billing(setOf(EngineRole.TEXT)) != null,
            downloadsCharge = subjects.associate { it.type to (global.billing(it.roles) != null) },
            paced = global.paced,
            pageReader = global.manga.reader,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_MILLIS), TranslationSetupFacts())

    val offered: StateFlow<List<TranslationEngine>> = flow { emit(withIOContext { engines.offered() }) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val models: StateFlow<ModelListing>
        field = MutableStateFlow<ModelListing>(ModelListing.Closed)

    private var listing: Job? = null

    /**
     * Opens the picker of the model setting [key] on [engine]'s list, asked again on each open since a key or address
     * may have changed.
     */
    fun listModels(engine: TranslationEngine, key: String) {
        listing?.cancel()
        models.value = ModelListing.Loading(key)
        // The answer is written on Main, where cancel runs, and withIOContext drops it once cancelled: so an earlier,
        // slower listing never lands over a newer one, nor reopens a closed picker
        listing = viewModelScope.launchUI {
            models.value = try {
                ModelListing.Listed(key, withIOContext { engine.models() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: TranslationFailure) {
                ModelListing.Failed(key, e.code, e.message.orEmpty())
            } catch (e: Exception) {
                ModelListing.Failed(key, ErrorCode.UNKNOWN, engine.wordsOf(e))
            }
        }
    }

    fun closeModels() {
        listing?.cancel()
        models.value = ModelListing.Closed
    }

    init {
        // The queue reads its file only when first touched, so a queue saved before a restart counts here too
        viewModelScope.launch { queue.restore() }
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}
