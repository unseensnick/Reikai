package reikai.presentation.translate

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import reikai.domain.entry.EntryId
import reikai.presentation.details.DetailsChapterTranslation
import reikai.translate.SeriesLanguage
import reikai.translate.TitleTranslator
import reikai.translate.creditedAs
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/** A details page's title, description and tags translated, for display; null fields were not translated. */
data class DetailsTranslation(
    val title: String?,
    val description: String?,
    val tags: List<String>? = null,
    /** The engine asked, credited under the answers. */
    val engine: String? = null,
    /** Not asked, since the engine charges and nothing here asks first. */
    val paid: Boolean = false,
    /** Why the engine answered nothing, where it said. */
    val error: ErrorCode? = null,
)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class DetailsTranslationModel(
    private val translator: TitleTranslator,
    private val languages: SeriesLanguage,
) : ViewModel() {

    /** Null while the translation is on its way. */
    val translation: StateFlow<DetailsTranslation?>
        field = MutableStateFlow<DetailsTranslation?>(null)

    private var asking: Job? = null
    private var asked: List<Any?>? = null

    /**
     * [series]' text, read in the language its chapters are; [chapter], the text a passage was selected from, is
     * identified in place of the passage where nothing names a language, since a few words are too few to tell. Asked
     * the same again, as a rotated dialog does, the answer held or on its way stands until [close].
     */
    fun translate(series: EntryId, title: String, description: String?, tags: List<String>, chapter: String?) {
        val request = listOf(series, title, description, tags, chapter)
        if (request == asked) return
        asked = request
        translation.value = null
        // The page's text changed while one was out, whose answer is for the text before
        asking?.cancel()
        asking = viewModelScope.launch {
            val engine = withIOContext { translator.inUse() }
            // Nothing here asks before spending, so an engine that charges is not asked
            if (engine?.chargesPerUse == true) {
                translation.value = DetailsTranslation(null, null, engine = engine.name, paid = true)
                return@launch
            }
            val result = withIOContext {
                engine?.let {
                    val prose = listOfNotNull(title, description)
                    // Tags are not identified, since many sources write them in English whatever the text is in
                    translator.translate(prose + tags, languages.of(series, chapter ?: prose.joinToString("\n")), it)
                }
            }
            val answers = result?.translations.orEmpty()
            translation.value = DetailsTranslation(
                answers[title],
                description?.let(answers::get),
                tagsOf(tags, answers),
                engine?.name,
                error = result?.error,
            )
        }
    }

    /** The dialog was closed: this outlives it, so its answer would show first in the next one opened. */
    fun close() {
        asking?.cancel()
        asked = null
        translation.value = null
    }
}

/**
 * [tags] as [answers] translate them, in the page's order; one left unanswered keeps its own spelling, so the list
 * stays whole. Null when none was answered, which reads as the tags not translated.
 */
internal fun tagsOf(tags: List<String>, answers: Map<String, String>): List<String>? =
    tags.map { answers[it] ?: it }.takeIf { tags.any(answers::containsKey) }

/** Whether translation is switched on, and whether an engine is set up, which Translate title and description needs. */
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

/** The page's title and description in your language, selectable to copy; the page itself is left as it is. */
@Composable
fun DetailsTranslationDialog(
    series: EntryId,
    title: String,
    description: String?,
    tags: List<String>,
    onDismissRequest: () -> Unit,
) {
    val model = metroViewModel<DetailsTranslationModel>()
    LaunchedEffect(series, title, description, tags) { model.translate(series, title, description, tags, null) }
    val translation by model.translation.collectAsState()
    val close = {
        model.close()
        onDismissRequest()
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(MR.strings.action_translate_details)) },
        text = {
            val shown = translation
            if (shown == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (shown.paid) {
                Text(stringResource(MR.strings.translation_details_paid, shown.engine.orEmpty()))
            } else if (shown.title == null && shown.description == null && shown.tags == null) {
                Text(
                    failedText(
                        shown.error,
                        MR.strings.translation_failed_details,
                        MR.strings.translation_failed_details_because,
                    ),
                )
            } else {
                SelectionContainer {
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                        Text(shown.title ?: title, style = MaterialTheme.typography.titleMedium)
                        shown.tags?.let {
                            Text(
                                it.joinToString(" · "),
                                modifier = Modifier.padding(top = 4.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val text = shown.description ?: description
                        if (text != null) Text(text, modifier = Modifier.padding(top = 8.dp))
                        EngineCredit(shown.engine)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(MR.strings.action_close)) } },
    )
}

/** A passage the reader selected, with its translation under it, both selectable to copy. */
@Composable
fun PassageTranslationDialog(novelId: Long, text: String, chapter: String?, onDismissRequest: () -> Unit) {
    val model = metroViewModel<DetailsTranslationModel>()
    LaunchedEffect(novelId, text) {
        model.translate(EntryId.Novel(novelId), text, description = null, tags = emptyList(), chapter)
    }
    val translation by model.translation.collectAsState()
    val close = {
        model.close()
        onDismissRequest()
    }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(stringResource(MR.strings.translation_translate)) },
        text = {
            SelectionContainer {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        text,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val shown = translation
                    when {
                        shown == null -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
                        shown.paid -> Text(
                            stringResource(MR.strings.translation_details_paid, shown.engine.orEmpty()),
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        shown.title == null -> Text(
                            failedText(
                                shown.error,
                                MR.strings.translation_failed_passage,
                                MR.strings.translation_failed_passage_because,
                            ),
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        else -> {
                            Text(shown.title, modifier = Modifier.padding(top = 12.dp))
                            EngineCredit(shown.engine)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(MR.strings.action_close)) } },
    )
}

/** Which engine translated what the dialog shows, as the reader's line names it. */
@Composable
private fun EngineCredit(engine: String?) {
    if (engine == null) return
    Text(
        stringResource(MR.strings.translation_line_translated_by, creditedAs(engine)),
        modifier = Modifier.padding(top = 8.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

// The engine's reason where it gave one, else what was not translated
@Composable
private fun failedText(error: ErrorCode?, otherwise: StringResource, because: StringResource): String =
    error?.let { stringResource(because, engineErrorText(it)) } ?: stringResource(otherwise)
