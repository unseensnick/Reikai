package reikai.presentation.translate

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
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
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationEngines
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

    init {
        // The queue reads its file only when first touched, so a queue saved before a restart counts here too
        viewModelScope.launch { queue.restore() }
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}
