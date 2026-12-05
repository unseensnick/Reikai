package reikai.presentation.translate

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactory
import dev.zacsweers.metrox.viewmodel.ManualViewModelAssistedFactoryKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import reikai.domain.source.SourceKey
import reikai.novel.translate.TitleTranslator
import tachiyomi.core.common.util.lang.withIOContext

/**
 * The titles a per-source browse grid shows, translated for display: rows report their title as they come on screen,
 * and those reported within a moment go out as one batch, so a page costs one request.
 */
@AssistedInject
class BrowseTitlesModel(
    @Assisted private val source: SourceKey,
    private val translator: TitleTranslator,
) : ViewModel() {

    /** Translated titles by row key; a row missing from it shows its own. */
    val titles: StateFlow<Map<String, String>>
        field = MutableStateFlow(emptyMap())

    private val pending = mutableMapOf<String, String>()

    // Every row reported, so a title asked before its answer could come is asked again; touched only on Main
    private val seen = mutableMapOf<String, String>()
    private var batch: Job? = null

    init {
        viewModelScope.launch {
            translator.targetChanges.collect {
                titles.value = emptyMap()
                retry()
            }
        }
        viewModelScope.launch { translator.modelsReady.collect { retry() } }
    }

    /** A row came on screen with [title]; nothing is sent while titles are not translated. */
    fun shown(key: String, title: String) {
        if (!translator.enabled || key in seen) return
        seen[key] = title
        ask(mapOf(key to title))
    }

    private fun retry() {
        if (translator.enabled) ask(seen.filterKeys { it !in titles.value })
    }

    private fun ask(rows: Map<String, String>) {
        pending += rows
        if (pending.isEmpty() || batch?.isActive == true) return
        // On Main, where rows report, so the pending rows are only ever touched there
        batch = viewModelScope.launch {
            // Rows that came on screen while a batch was out go in the next one
            while (pending.isNotEmpty()) {
                delay(BATCH_WINDOW_MS)
                val rows = pending.toMap().also { pending.clear() }
                val answers = withIOContext { translator.translate(rows.values, translator.languageOf(source)) }
                val translated = rows.mapNotNull { (key, title) -> answers[title]?.let { key to it } }
                titles.update { it + translated }
            }
        }
    }

    @AssistedFactory
    @ManualViewModelAssistedFactoryKey
    @ContributesIntoMap(AppScope::class)
    interface Factory : ManualViewModelAssistedFactory {
        fun create(source: SourceKey): BrowseTitlesModel
    }

    private companion object {
        // Long enough for a page of rows to come on screen together
        const val BATCH_WINDOW_MS = 300L
    }
}
