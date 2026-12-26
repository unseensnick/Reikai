package reikai.presentation.translate

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import mihon.app.di.appGraph
import reikai.presentation.details.DetailsChapterTranslation

/** Whether translation is switched on, and whether an engine is set up, which translating anything needs. */
@Immutable
data class DetailsTranslationSetup(val isOn: Boolean = false, val hasEngine: Boolean = false) {

    /** What a details page offers of its chapters' translation, one rule for both types; null while off. */
    fun chapters(
        translateDownloaded: (() -> Unit)?,
        translateSelected: (again: Boolean) -> Unit,
        deleteSelected: () -> Unit,
        exportSelected: (() -> Unit)? = null,
    ): DetailsChapterTranslation? = if (isOn) {
        DetailsChapterTranslation(hasEngine, translateDownloaded, translateSelected, deleteSelected, exportSelected)
    } else {
        null
    }
}

/**
 * What a details page and the library offer of translation, for manga and novels alike: while off no translation
 * action, not even deleting saved translations. Followed from the settings, so the switch coming on reaches a page
 * already open; built off the main thread, off until known.
 */
@Composable
fun detailsTranslationSetup(): DetailsTranslationSetup {
    val context = LocalContext.current
    val planning = remember { context.appGraph.translationPlanning }
    return produceState(DetailsTranslationSetup()) {
        planning.setup.map { DetailsTranslationSetup(it.isOn, hasEngine = it.engine != null) }
            .distinctUntilChanged()
            .collect { value = it }
    }.value
}
