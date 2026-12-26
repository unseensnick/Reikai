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
import androidx.compose.ui.Modifier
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
import kotlinx.coroutines.launch
import reikai.domain.entry.EntryId
import reikai.translate.SeriesLanguage
import reikai.translate.TitleTranslator
import reikai.translate.creditedAs
import reikai.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/** A passage translated, for display; a null [text] was not. */
data class PassageTranslation(
    val text: String?,
    /** The engine asked, credited under the answer. */
    val engine: String? = null,
    /** Not asked, since the engine charges and nothing here asks first. */
    val paid: Boolean = false,
    /** Why the engine answered nothing, where it said. */
    val error: ErrorCode? = null,
)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class PassageTranslationModel(
    private val translator: TitleTranslator,
    private val languages: SeriesLanguage,
) : ViewModel() {

    /** Null while the translation is on its way. */
    val translation: StateFlow<PassageTranslation?>
        field = MutableStateFlow<PassageTranslation?>(null)

    private var asking: Job? = null
    private var asked: List<Any?>? = null

    /**
     * [text] of [series], read in the language its chapters are; [chapter], the text it was selected from, is
     * identified in its place where nothing names a language, since a few words are too few to tell. Asked the same
     * again, as a rotated dialog does, the answer held or on its way stands until [close].
     */
    fun translate(series: EntryId, text: String, chapter: String?) {
        val request = listOf(series, text, chapter)
        if (request == asked) return
        asked = request
        translation.value = null
        // Another passage was selected while one was out
        asking?.cancel()
        asking = viewModelScope.launch {
            val engine = withIOContext { translator.inUse() }
            // Nothing here asks before spending, so an engine that charges is not asked
            if (engine?.chargesPerUse == true) {
                translation.value = PassageTranslation(null, engine = engine.name, paid = true)
                return@launch
            }
            val result = withIOContext {
                engine?.let { translator.translate(listOf(text), languages.of(series, chapter ?: text), it) }
            }
            translation.value = PassageTranslation(result?.translations?.get(text), engine?.name, error = result?.error)
        }
    }

    /** The dialog was closed: this outlives it, so its answer would show first in the next one opened. */
    fun close() {
        asking?.cancel()
        asked = null
        translation.value = null
    }
}

/** A passage the reader selected, with its translation under it, both selectable to copy. */
@Composable
fun PassageTranslationDialog(novelId: Long, text: String, chapter: String?, onDismissRequest: () -> Unit) {
    val model = metroViewModel<PassageTranslationModel>()
    LaunchedEffect(novelId, text) {
        model.translate(EntryId.Novel(novelId), text, chapter)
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
                        shown.text == null -> Text(
                            failedText(
                                shown.error,
                                MR.strings.translation_failed_passage,
                                MR.strings.translation_failed_passage_because,
                            ),
                            modifier = Modifier.padding(top = 12.dp),
                        )
                        else -> {
                            Text(shown.text, modifier = Modifier.padding(top = 12.dp))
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
