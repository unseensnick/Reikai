package reikai.presentation.translate

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Check
import reikai.translate.engine.ListedModel
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Picks the model an AI engine asks for: the server's list, loading or failed, with [recommended] first and a
 * search that also takes a name typed in full, for a model the server does not list.
 */
@Composable
fun ModelPickerDialog(
    models: List<ListedModel>?,
    error: String?,
    current: String,
    recommended: List<String>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by rememberSaveable { mutableStateOf("") }
    val typed = query.trim()
    // An id once, since a row is keyed by it: a server may list one twice, or two that match once "models/" is cut
    val matching = models.orEmpty().distinctBy { it.id }.filter {
        it.id.contains(typed, ignoreCase = true) || it.name.contains(typed, ignoreCase = true)
    }
    // Only a recommendation the server still lists, so a retired model is never offered
    val top = recommended.mapNotNull { id -> matching.firstOrNull { it.id == id } }
    // How many the server listed, whatever the search shows of them
    val listed = models.orEmpty().distinctBy { it.id }.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.pref_translation_model)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text(stringResource(MR.strings.translation_model_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    if (typed.isNotEmpty() && matching.none { it.id == typed }) {
                        item {
                            ModelRow(stringResource(MR.strings.translation_model_use, typed), null, false) {
                                onPick(typed)
                            }
                        }
                    }
                    when {
                        error != null -> item { Text(error, color = MaterialTheme.colorScheme.error) }
                        models == null -> item {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                                Text(
                                    stringResource(MR.strings.translation_models_loading),
                                    Modifier.padding(start = 12.dp),
                                )
                            }
                        }
                        models.isEmpty() -> item { Text(stringResource(MR.strings.translation_models_none_listed)) }
                    }
                    if (top.isNotEmpty()) {
                        item { Header(stringResource(MR.strings.translation_models_recommended)) }
                        items(top, key = {
                            "top:${it.id}"
                        }) { ModelRow(it.name, it.id, it.id == current) { onPick(it.id) } }
                    }
                    if (listed > 0) item { Header(stringResource(MR.strings.translation_models_all, listed)) }
                    items(matching, key = { it.id }) { ModelRow(it.name, it.id, it.id == current) { onPick(it.id) } }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

@Composable
private fun Header(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 12.dp, bottom = 4.dp),
    )
}

/** A model by its [name], with its [id] beneath when the two differ, since the id is what a request names. */
@Composable
private fun ModelRow(name: String, id: String?, picked: Boolean, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .selectable(selected = picked, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 10.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            if (id != null && id != name) {
                Text(id, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (picked) {
            Icon(
                MaterialSymbols.Rounded.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        }
    }
}
