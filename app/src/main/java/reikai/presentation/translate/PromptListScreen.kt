package reikai.presentation.translate

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.Serializable
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Add
import mihon.icons.materialsymbols.rounded.Delete
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import java.util.UUID

/** The saved prompts an AI engine is sent, each editable; reached from the translation settings. */
@Serializable
data object PromptListRoute : NavKey

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class PromptListModel(private val preferences: TranslationPreferences) : ViewModel() {

    val prompts: StateFlow<List<TranslationPrompt>> = preferences.prompts().changes()
        .stateIn(viewModelScope, SharingStarted.Eagerly, preferences.prompts().get())

    /** Saves [prompt] in its place, or as a new one at the end. */
    fun save(prompt: TranslationPrompt) {
        val list = preferences.prompts().get()
        val at = list.indexOfFirst { it.id == prompt.id }
        preferences.prompts().set(if (at >= 0) list.toMutableList().also { it[at] = prompt } else list + prompt)
        // The global prompt is never a rewrite, so one turned into a rewrite stops being the global one
        if (prompt.rewrite && preferences.promptId().get() == prompt.id) {
            preferences.promptId().set(TranslationPrompt.TRANSLATE)
        }
    }

    fun delete(prompt: TranslationPrompt) {
        if (prompt.id == TranslationPrompt.TRANSLATE) return
        preferences.prompts().set(preferences.prompts().get().filter { it.id != prompt.id })
        if (preferences.promptId().get() == prompt.id) preferences.promptId().set(TranslationPrompt.TRANSLATE)
    }
}

@Composable
fun PromptListScreen() {
    val navigator = LocalNavigator.current
    val model = metroViewModel<PromptListModel>()
    val prompts by model.prompts.collectAsState()
    Surface(Modifier.fillMaxSize()) {
        PromptListContent(prompts, onSave = model::save, onDelete = model::delete, onClose = navigator::pop)
    }
}

@Composable
fun PromptListContent(
    prompts: List<TranslationPrompt>,
    onSave: (TranslationPrompt) -> Unit,
    onDelete: (TranslationPrompt) -> Unit,
    onClose: () -> Unit,
) {
    var editing by remember { mutableStateOf<TranslationPrompt?>(null) }
    Column(Modifier.fillMaxSize()) {
        AppBar(
            title = stringResource(MR.strings.pref_translation_prompts),
            navigateUp = onClose,
            actions = {
                IconButton(onClick = { editing = TranslationPrompt(UUID.randomUUID().toString(), "", "") }) {
                    Icon(MaterialSymbols.Rounded.Add, contentDescription = stringResource(MR.strings.prompt_add))
                }
            },
        )
        LazyColumn(Modifier.fillMaxSize()) {
            items(prompts, key = { it.id }) { prompt ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { editing = prompt }
                        .padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(prompt.name, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            if (prompt.rewrite) stringResource(MR.strings.prompt_rewrite_mark) else prompt.text,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (prompt.id != TranslationPrompt.TRANSLATE) {
                        IconButton(onClick = { onDelete(prompt) }) {
                            Icon(
                                MaterialSymbols.Rounded.Delete,
                                contentDescription = stringResource(MR.strings.action_delete),
                            )
                        }
                    }
                }
            }
        }
    }
    editing?.let { prompt ->
        PromptDialog(
            initial = prompt,
            onDismiss = { editing = null },
            onSave = {
                onSave(it)
                editing = null
            },
        )
    }
}

@Composable
private fun PromptDialog(initial: TranslationPrompt, onDismiss: () -> Unit, onSave: (TranslationPrompt) -> Unit) {
    var name by rememberSaveable { mutableStateOf(initial.name) }
    var text by rememberSaveable { mutableStateOf(initial.text) }
    var rewrite by rememberSaveable { mutableStateOf(initial.rewrite) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (initial.name.isEmpty()) MR.strings.prompt_add else MR.strings.prompt_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(MR.strings.name)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(stringResource(MR.strings.prompt_text)) },
                    supportingText = { Text(stringResource(MR.strings.prompt_placeholders)) },
                    modifier = Modifier.heightIn(min = 160.dp, max = 320.dp),
                )
                // The built-in Translate is what every other choice falls back to, so it stays a translation
                if (initial.id != TranslationPrompt.TRANSLATE) {
                    Row(
                        Modifier.fillMaxWidth().clickable { rewrite = !rewrite },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = rewrite, onCheckedChange = null)
                        Column(Modifier.padding(start = 8.dp)) {
                            Text(stringResource(MR.strings.prompt_rewrite))
                            Text(
                                stringResource(MR.strings.prompt_rewrite_summary),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && text.isNotBlank(),
                onClick = { onSave(initial.copy(name = name.trim(), text = text.trim(), rewrite = rewrite)) },
            ) { Text(stringResource(MR.strings.action_save)) }
        },
    )
}
