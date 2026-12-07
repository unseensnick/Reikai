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
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import reikai.domain.entry.EntryId
import reikai.domain.source.SourceKey
import reikai.novel.translate.TitleTranslator
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/** A details page's title, description and tags translated, for display; null fields were not translated. */
data class DetailsTranslation(val title: String?, val description: String?, val tags: List<String>? = null)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class DetailsTranslationModel(private val translator: TitleTranslator) : ViewModel() {

    /** Null while the translation is on its way. */
    val translation: StateFlow<DetailsTranslation?>
        field = MutableStateFlow<DetailsTranslation?>(null)

    private var asking: Job? = null

    /** [series] names the series whose own source language applies. */
    fun translate(source: SourceKey, title: String, description: String?, tags: List<String>, series: EntryId?) {
        translation.value = null
        // The page's text changed while one was out, whose answer is for the text before
        asking?.cancel()
        asking = viewModelScope.launch {
            val answers = withIOContext {
                translator.translate(listOfNotNull(title, description) + tags, translator.languageOf(source, series))
            }
            translation.value =
                DetailsTranslation(answers[title], description?.let(answers::get), tagsOf(tags, answers))
        }
    }
}

/**
 * [tags] as [answers] translate them, in the page's order; one left unanswered keeps its own spelling, so the list
 * stays whole. Null when none was answered, which reads as the tags not translated.
 */
internal fun tagsOf(tags: List<String>, answers: Map<String, String>): List<String>? =
    tags.map { answers[it] ?: it }.takeIf { tags.any(answers::containsKey) }

/**
 * Whether a details page offers Translate title and description, for manga and novels alike: an engine is set up.
 * Read off the main thread, since it reads the engine settings; false until known.
 */
@Composable
fun translatesDetails(): Boolean {
    val context = LocalContext.current
    val translator = remember { context.appGraph.titleTranslator }
    return produceState(false) { value = withIOContext { translator.hasEngine } }.value
}

/**
 * Whether translation is switched on at all: while off a details page offers no translation action, not even
 * deleting saved translations. [mangaPages] asks for Translate manga pages too, which fetches the page models a
 * manga chapter's translation needs. Read off the main thread; false until known.
 */
@Composable
fun translationIsOn(mangaPages: Boolean = false): Boolean {
    val context = LocalContext.current
    val preferences = remember { context.appGraph.translationPreferences }
    return produceState(false) {
        value =
            withIOContext { preferences.enabled().get() && (!mangaPages || preferences.translateMangaPages().get()) }
    }.value
}

/** The page's title and description in your language, selectable to copy; the page itself is left as it is. */
@Composable
fun DetailsTranslationDialog(
    source: SourceKey,
    title: String,
    description: String?,
    tags: List<String>,
    series: EntryId?,
    onDismissRequest: () -> Unit,
) {
    val model = metroViewModel<DetailsTranslationModel>()
    LaunchedEffect(source, title, description, tags) { model.translate(source, title, description, tags, series) }
    val translation by model.translation.collectAsState()
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.action_translate_details)) },
        text = {
            val shown = translation
            if (shown == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else if (shown.title == null && shown.description == null && shown.tags == null) {
                Text(stringResource(MR.strings.translation_failed_details))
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
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_close)) } },
    )
}

/** A passage the reader selected, with its translation under it, both selectable to copy. */
@Composable
fun PassageTranslationDialog(source: SourceKey, novelId: Long, text: String, onDismissRequest: () -> Unit) {
    val model = metroViewModel<DetailsTranslationModel>()
    LaunchedEffect(source, text) {
        model.translate(source, text, description = null, tags = emptyList(), EntryId.Novel(novelId))
    }
    val translation by model.translation.collectAsState()
    AlertDialog(
        onDismissRequest = onDismissRequest,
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
                        shown.title == null -> Text(
                            stringResource(MR.strings.translation_failed_passage),
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        else -> Text(shown.title, modifier = Modifier.padding(top = 12.dp))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_close)) } },
    )
}
