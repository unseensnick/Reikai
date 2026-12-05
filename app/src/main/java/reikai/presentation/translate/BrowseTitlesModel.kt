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
 * and those reported within a moment go out as one batch, so a page costs one request. A row left unanswered goes
 * in the next batch too, once, so a passing failure costs one retry and a title the engine always fails is not paid
 * for on every page; a language model landing or a new target language asks for every unanswered row again.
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
    private val tries = mutableMapOf<String, Int>()
    private var asking = false
    private var settingsChanges = 0
    private var batch: Job? = null

    init {
        viewModelScope.launch {
            translator.settingsChanges.collect {
                settingsChanges++
                titles.value = emptyMap()
                askAgain()
            }
        }
        viewModelScope.launch { translator.modelsReady.collect { askAgain() } }
    }

    /** A row came on screen with [title], or its title changed while it was. */
    fun shown(key: String, title: String) {
        if (shown[key] == title) return
        shown[key] = title
        tries -= key
        titles.update { it - key }
        ask()
    }

    private fun askAgain() {
        tries.clear()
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
                // Once a batch, off Main: the first read builds the engines
                if (!withIOContext { translator.enabled }) return@launch
                // The latest first, so rows on screen are asked before older ones a failing engine left behind
                val rows = shown.filterKeys { it !in titles.value && tries.getOrDefault(it, 0) < MAX_TRIES }
                    .entries.toList().takeLast(MAX_BATCH)
                    .associate { it.key to it.value }
                if (rows.isEmpty()) continue
                rows.keys.forEach { tries[it] = tries.getOrDefault(it, 0) + 1 }
                val asked = settingsChanges
                val answers = withIOContext { translator.translate(rows.values, translator.languageOf(source)) }
                // Asked under the settings before, so its answers would stay in that language or engine's
                if (asked != settingsChanges) continue
                // Only to a row still showing the title asked about; one renamed meanwhile is asked again
                titles.update {
                    it + rows.filter { (key, title) -> shown[key] == title }
                        .mapNotNull { (key, title) -> answers[title]?.let { key to it } }
                }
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
        const val MAX_TRIES = 2
    }
}
