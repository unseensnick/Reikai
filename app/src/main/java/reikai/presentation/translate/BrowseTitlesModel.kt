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
 * and those reported within a moment go out as one batch, so a page costs one request. Every batch asks for each row
 * shown and not yet answered, so a row asked while a language model downloaded, or while the engine failed, is asked
 * again with the next; a model landing or a new target language sends one of its own.
 */
@AssistedInject
class BrowseTitlesModel(
    @Assisted private val source: SourceKey,
    private val translator: TitleTranslator,
) : ViewModel() {

    /** Translated titles by row key; a row missing from it shows its own. */
    val titles: StateFlow<Map<String, String>>
        field = MutableStateFlow(emptyMap())

    // Touched only on Main, where rows report and the batches run
    private val shown = mutableMapOf<String, String>()
    private var asking = false
    private var targetChanges = 0
    private var batch: Job? = null

    init {
        viewModelScope.launch {
            translator.targetChanges.collect {
                targetChanges++
                titles.value = emptyMap()
                ask()
            }
        }
        viewModelScope.launch { translator.modelsReady.collect { ask() } }
    }

    /** A row came on screen with [title]. */
    fun shown(key: String, title: String) {
        if (key in shown) return
        shown[key] = title
        ask()
    }

    private fun ask() {
        asking = true
        if (batch?.isActive == true) return
        batch = viewModelScope.launch {
            // Rows that came on screen while a batch was out go in the next one
            while (asking) {
                asking = false
                delay(BATCH_WINDOW_MS)
                // Read once a batch, not once a row
                if (!translator.enabled) return@launch
                // The latest first, so rows on screen are asked before older ones a failing engine left behind
                val rows = shown.filterKeys { it !in titles.value }.entries.toList().takeLast(MAX_BATCH)
                    .associate { it.key to it.value }
                if (rows.isEmpty()) continue
                val target = targetChanges
                val answers = withIOContext { translator.translate(rows.values, translator.languageOf(source)) }
                // Asked in the language before, so its answers would stay in that one
                if (target != targetChanges) continue
                titles.update { it + rows.mapNotNull { (key, title) -> answers[title]?.let { key to it } } }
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

        // A few pages of rows, so a long run of failures never grows one request past an engine's limit
        const val MAX_BATCH = 60
    }
}
