package reikai.presentation.translate

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import reikai.domain.source.SourceKey
import reikai.translate.TitleTranslator
import tachiyomi.core.common.util.lang.withIOContext

/**
 * The titles a browse screen shows, translated for display: rows report their title and source as they come on
 * screen, and those reported within a moment go out as one batch per source language, one request at a time, so a
 * page of a per-source grid costs one request and a global search no burst. A row left unanswered goes
 * in the next batch too, once, so a passing failure costs one retry and a title the engine always fails is not paid
 * for on every page; a language model landing or a new target language asks for every unanswered row again.
 */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class BrowseTitlesModel(
    private val translator: TitleTranslator,
) : ViewModel() {

    /** Translated titles by row key; a row missing from it shows its own. */
    val titles: StateFlow<Map<String, String>>
        field = MutableStateFlow(emptyMap())

    // Touched only on Main, where rows report and the batches run
    private val shown = mutableMapOf<String, Shown>()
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
        viewModelScope.launch { translator.modelsChanged.collect { askAgain() } }
    }

    /** A row of [source] came on screen with [title], or its title changed while it was. */
    fun shown(source: SourceKey, key: String, title: String) {
        if (shown[key]?.title == title) return
        shown[key] = Shown(source, title)
        tries -= key
        titles.update { if (key in it) it - key else it }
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
                // With the engine, before anything waits, so a change made meanwhile leaves nothing of that engine's
                val asked = settingsChanges
                // Once a batch, off Main: the first read builds the engines. A change made meanwhile may bring one
                val engine = withIOContext { translator.freeEngine() } ?: continue
                // The latest first, so rows on screen are asked before older ones a failing engine left behind
                val untitled = shown.filterKeys { it !in titles.value && tries.getOrDefault(it, 0) < MAX_TRIES }
                // Rows with nothing to translate take no place in a batch
                val languages = withIOContext {
                    untitled.values.map { it.source }.distinct().associateWith { translator.languageOf(it) }
                        .filterValues { translator.translates(it, engine) }
                }
                val waiting = untitled.entries.filter { it.value.source in languages }
                val rows = waiting.takeLast(MAX_BATCH).associate { it.key to it.value }
                if (rows.isEmpty()) continue
                // Its own ask follows, with the rows' tries counted afresh
                if (asked != settingsChanges) continue
                rows.keys.forEach { tries[it] = tries.getOrDefault(it, 0) + 1 }
                var failed = false
                var answered = false
                for ((from, group) in rows.entries.groupBy { languages.getValue(it.value.source) }) {
                    val (answers, error) =
                        withIOContext { translator.translate(group.map { it.value.title }, from, engine) }
                    if (error != null) failed = true
                    if (answers.isNotEmpty()) answered = true
                    // Asked under the settings before, so its answers would stay in that language or engine's
                    if (asked != settingsChanges) break
                    // Only to a row still showing the title asked about; one renamed meanwhile is asked again
                    titles.update {
                        it + group.filter { (key, row) -> shown[key] == row }
                            .mapNotNull { (key, row) -> answers[row.title]?.let { key to it } }
                    }
                }
                // The rows over the cap follow by themselves, unless the engine is down, answering none of a batch: then
                // they wait until a row or a setting asks again. One language it refuses holds back no other
                if (waiting.size > rows.size && (answered || !failed)) asking = true
            }
        }
    }

    private data class Shown(val source: SourceKey, val title: String)

    private companion object {
        // Long enough for a page of rows to come on screen together
        const val BATCH_WINDOW_MS = 300L

        // A few pages of rows, so a long run of failures never grows one request past an engine's limit
        const val MAX_BATCH = 60
        const val MAX_TRIES = 2
    }
}
