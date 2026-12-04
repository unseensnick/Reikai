package reikai.presentation.character

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.components.AppBar
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Add
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.Edit
import reikai.domain.character.CharacterSheet
import reikai.domain.character.SheetCharacter
import reikai.domain.character.SheetRelation
import reikai.domain.character.characterNameKey
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen

/**
 * An entry's character sheet: the list, and over it the character being edited. Going from one character to a
 * related one is state here rather than a route, since the reader has no Navigation 3 display; Back steps back.
 */
@Composable
fun CharacterSheetContent(model: CharacterSheetModel, onClose: () -> Unit, modifier: Modifier = Modifier) {
    var stack by remember { mutableStateOf(emptyList<CharacterEditSession>()) }
    val open = { character: SheetCharacter? ->
        // Going back to a character already open returns to its editor, so one character never has two drafts
        val at = character?.let { target -> stack.indexOfFirst { it.id.value == target.id } } ?: -1
        stack = if (at >= 0) stack.take(at + 1) else stack + model.open(character)
    }
    val back = { stack = stack.dropLast(1) }
    BackHandler(enabled = stack.isNotEmpty(), onBack = back)
    val top = stack.lastOrNull()
    if (top == null) {
        CharacterList(model, onClose, onOpen = open, modifier)
    } else {
        key(top) {
            CharacterEditor(
                model = model,
                session = top,
                onBack = back,
                onOpen = open,
                onDeleted = { id -> stack = stack.filter { it.id.value != id } },
                modifier = modifier,
            )
        }
    }
}

@Composable
private fun CharacterList(
    model: CharacterSheetModel,
    onClose: () -> Unit,
    onOpen: (SheetCharacter?) -> Unit,
    modifier: Modifier,
) {
    val sheet = model.sheet.collectAsState().value
    val listed by model.listed.collectAsState()
    val query by model.query.collectAsState()
    Column(modifier.fillMaxSize()) {
        AppBar(
            title = stringResource(MR.strings.action_characters),
            navigateUp = onClose,
            navigationIcon = MaterialSymbols.Rounded.Close,
            actions = {
                IconButton(onClick = { onOpen(null) }) {
                    Icon(MaterialSymbols.Rounded.Add, contentDescription = stringResource(MR.strings.character_add))
                }
            },
        )
        when {
            sheet == null -> Unit
            sheet.characters.isEmpty() -> EmptyScreen(MR.strings.character_none)
            else -> {
                OutlinedTextField(
                    value = query,
                    onValueChange = model::search,
                    placeholder = { Text(stringResource(MR.strings.character_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
                LazyColumn(Modifier.fillMaxSize().imePadding()) {
                    items(listed, key = { it.id }) { character ->
                        CharacterRow(character, onClick = { onOpen(character) })
                    }
                    if (listed.isEmpty()) {
                        item {
                            Text(
                                stringResource(MR.strings.no_results_found),
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CharacterRow(character: SheetCharacter, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(character.name, style = MaterialTheme.typography.bodyLarge)
        val aliases = character.aliases.lines().filter { it.isNotBlank() }.joinToString()
        if (aliases.isNotEmpty()) {
            Text(
                aliases,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun CharacterEditor(
    model: CharacterSheetModel,
    session: CharacterEditSession,
    onBack: () -> Unit,
    onOpen: (SheetCharacter) -> Unit,
    onDeleted: (Long) -> Unit,
    modifier: Modifier,
) {
    // Leaving the editor by any way (Back, a dismissed sheet, a related character) writes the last keystroke
    DisposableEffect(session) { onDispose { session.flush() } }
    val sheet = model.sheet.collectAsState().value ?: CharacterSheet.EMPTY
    val text by session.text.collectAsState()
    val id by session.id.collectAsState()
    var deleting by remember { mutableStateOf(false) }
    var relationDialog by remember { mutableStateOf<RelationDialog?>(null) }
    val byId = remember(sheet) { sheet.characters.associateBy { it.id } }
    Column(modifier.fillMaxSize()) {
        AppBar(
            title = text.name.ifBlank { stringResource(MR.strings.character_new) },
            navigateUp = onBack,
            actions = {
                if (id != null) {
                    IconButton(onClick = { deleting = true }) {
                        Icon(
                            MaterialSymbols.Rounded.Delete,
                            contentDescription = stringResource(MR.strings.action_delete),
                        )
                    }
                }
            },
        )
        Column(
            Modifier
                .verticalScroll(rememberScrollState())
                .imePadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val key = characterNameKey(text.name)
            val shared = key.isNotEmpty() && sheet.characters.any { it.id != id && characterNameKey(it.name) == key }
            OutlinedTextField(
                value = text.name,
                onValueChange = { session.edit(text.copy(name = it)) },
                label = { Text(stringResource(MR.strings.name)) },
                supportingText = if (shared) ({ Text(stringResource(MR.strings.character_name_shared)) }) else null,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = text.aliases,
                onValueChange = { session.edit(text.copy(aliases = it)) },
                label = { Text(stringResource(MR.strings.character_aliases)) },
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = text.description,
                onValueChange = { session.edit(text.copy(description = it)) },
                label = { Text(stringResource(MR.strings.character_description)) },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            val self = id ?: return@Column
            Text(stringResource(MR.strings.character_relations), style = MaterialTheme.typography.titleSmall)
            sheet.relations.filter { it.fromId == self }.forEach { relation ->
                val other = byId[relation.toId] ?: return@forEach
                RelationRow(
                    text = "${relation.label}: ${other.name}",
                    onClick = { onOpen(other) },
                    onEdit = { relationDialog = RelationDialog(relation) },
                    onDelete = { model.deleteRelation(relation.fromId, relation.toId, relation.label) },
                )
            }
            sheet.relations.filter { it.toId == self }.forEach { relation ->
                val other = byId[relation.fromId] ?: return@forEach
                RelationRow(
                    text = stringResource(MR.strings.character_relation_reverse, other.name, relation.label),
                    onClick = { onOpen(other) },
                )
            }
            if (sheet.characters.any { it.id != self }) {
                TextButton(onClick = { relationDialog = RelationDialog(null) }) {
                    Text(stringResource(MR.strings.character_relation_add))
                }
            }
        }
    }
    val self = id
    if (deleting && self != null) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            text = { Text(stringResource(MR.strings.character_delete, text.name)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleting = false
                        model.delete(self)
                        onDeleted(self)
                    },
                ) { Text(stringResource(MR.strings.action_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = false }) { Text(stringResource(MR.strings.action_cancel)) }
            },
        )
    }
    val dialog = relationDialog
    if (dialog != null && self != null) {
        RelationEditDialog(
            editing = dialog.editing,
            others = sheet.characters.filter { it.id != self }.sortedBy { characterNameKey(it.name) },
            onDismiss = { relationDialog = null },
            onSave = { toId, label ->
                relationDialog = null
                val replaced = dialog.editing
                if (replaced != null && replaced.toId != toId) {
                    model.deleteRelation(self, replaced.toId, replaced.label)
                    model.setRelation(self, toId, label, replacing = null)
                } else {
                    model.setRelation(self, toId, label, replacing = replaced?.label)
                }
            },
        )
    }
}

/** The relation being edited, or none for a new one. */
private data class RelationDialog(val editing: SheetRelation?)

@Composable
private fun RelationRow(
    text: String,
    onClick: () -> Unit,
    onEdit: (() -> Unit)? = null,
    onDelete: (() -> Unit)? = null,
) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick), verticalAlignment = Alignment.CenterVertically) {
        Text(text, modifier = Modifier.weight(1f).padding(vertical = 12.dp))
        if (onEdit != null) {
            IconButton(onClick = onEdit) {
                Icon(MaterialSymbols.Rounded.Edit, contentDescription = stringResource(MR.strings.action_edit))
            }
        }
        if (onDelete != null) {
            IconButton(onClick = onDelete) {
                Icon(MaterialSymbols.Rounded.Delete, contentDescription = stringResource(MR.strings.action_delete))
            }
        }
    }
}

@Composable
private fun RelationEditDialog(
    editing: SheetRelation?,
    others: List<SheetCharacter>,
    onDismiss: () -> Unit,
    onSave: (toId: Long, label: String) -> Unit,
) {
    var toId by remember { mutableStateOf(editing?.toId) }
    var label by remember { mutableStateOf(editing?.label.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.character_relation_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text(stringResource(MR.strings.character_relation_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    stringResource(MR.strings.character_pick),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = 12.dp),
                )
                others.forEach { other ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = toId == other.id, onClick = { toId = other.id }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = toId == other.id, onClick = null)
                        Text(other.name, modifier = Modifier.padding(start = 8.dp))
                    }
                }
            }
        },
        confirmButton = {
            val chosen = toId
            TextButton(
                enabled = chosen != null && label.isNotBlank(),
                onClick = { if (chosen != null) onSave(chosen, label.trim()) },
            ) { Text(stringResource(MR.strings.action_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}
