package reikai.presentation.translate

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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import kotlinx.serialization.Serializable
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Add
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.Lock
import mihon.icons.materialsymbols.rounded.LockOpen
import reikai.domain.entry.EntryId
import reikai.domain.translate.GlossaryTerm
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.RadioItem
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen

/** An entry's translation glossary, opened from its details page for the member it shows. */
@Serializable
data class GlossaryRoute(val entry: EntryId) : NavKey

@Composable
fun GlossaryScreen(entry: EntryId) {
    val navigator = LocalNavigator.current
    val model = assistedMetroViewModel<GlossaryModel, GlossaryModel.Factory> { create(entry) }
    val terms by model.terms.collectAsState()
    val groups by model.groups.collectAsState()
    val query by model.query.collectAsState()
    val own by model.own.collectAsState()
    val ownLanguage by model.ownLanguage.collectAsState()
    Surface(Modifier.fillMaxSize()) {
        GlossaryContent(
            header = {
                ownLanguage?.let { OwnLanguageRow(it, onPick = model::setSourceLanguage) }
                own?.let { OwnTranslationSection(it, onPrompt = model::setPrompt, onLearnNames = model::setLearnNames) }
            },
            loaded = terms != null,
            isEmpty = terms.isNullOrEmpty(),
            groups = groups,
            query = query,
            onSearch = model::search,
            onSave = model::save,
            onSetLocked = model::setLocked,
            onDelete = model::delete,
            onRetranslate = model::retranslate.takeIf { model.translatesText },
            showsTerms = model.translatesText,
            onClose = navigator::pop,
        )
    }
}

@Composable
fun GlossaryContent(
    loaded: Boolean,
    isEmpty: Boolean,
    groups: List<GlossaryGroup>,
    query: String,
    onSearch: (String) -> Unit,
    onSave: (old: GlossaryTerm?, term: GlossaryTerm) -> Unit,
    onSetLocked: (GlossaryTerm, Boolean) -> Unit,
    onDelete: (GlossaryTerm) -> Unit,
    /** Null where the entry has no epoch to renew. */
    onRetranslate: (() -> Unit)?,
    onClose: () -> Unit,
    /** The series' own translation settings, above its glossary. */
    header: @Composable () -> Unit = {},
    /** Whether the glossary is offered: a series whose text is translated beyond its titles. */
    showsTerms: Boolean = true,
) {
    // The term being edited; a new one is an empty term, null with no dialog open
    var editing by remember { mutableStateOf<Pair<GlossaryTerm?, GlossaryTerm>?>(null) }
    var confirmingRetranslate by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        AppBar(
            title = stringResource(MR.strings.action_translation),
            navigateUp = onClose,
            actions = {
                if (showsTerms) {
                    IconButton(onClick = { editing = null to GlossaryTerm("", "") }) {
                        Icon(MaterialSymbols.Rounded.Add, contentDescription = stringResource(MR.strings.glossary_add))
                    }
                }
                if (onRetranslate != null) {
                    AppBarActions(
                        listOf(
                            AppBar.OverflowAction(
                                title = stringResource(MR.strings.action_retranslate_novel),
                                onClick = { confirmingRetranslate = true },
                            ),
                        ),
                    )
                }
            },
        )
        header()
        when {
            !showsTerms || !loaded -> Unit
            isEmpty -> EmptyScreen(MR.strings.glossary_none)
            else -> {
                OutlinedTextField(
                    value = query,
                    onValueChange = onSearch,
                    placeholder = { Text(stringResource(MR.strings.glossary_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
                GlossaryList(
                    groups = groups,
                    onEdit = { editing = it to it },
                    onSetLocked = onSetLocked,
                    onDelete = onDelete,
                )
            }
        }
    }
    editing?.let { (old, draft) ->
        GlossaryTermDialog(
            initial = draft,
            isNew = old == null,
            onDismiss = { editing = null },
            onSave = {
                onSave(old, it)
                editing = null
            },
        )
    }
    if (confirmingRetranslate && onRetranslate != null) {
        AlertDialog(
            onDismissRequest = { confirmingRetranslate = false },
            title = { Text(stringResource(MR.strings.action_retranslate_novel)) },
            text = { Text(stringResource(MR.strings.retranslate_novel_confirm)) },
            dismissButton = {
                TextButton(onClick = { confirmingRetranslate = false }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmingRetranslate = false
                        onRetranslate()
                    },
                ) { Text(stringResource(MR.strings.action_ok)) }
            },
        )
    }
}

@Composable
private fun GlossaryList(
    groups: List<GlossaryGroup>,
    onEdit: (GlossaryTerm) -> Unit,
    onSetLocked: (GlossaryTerm, Boolean) -> Unit,
    onDelete: (GlossaryTerm) -> Unit,
) {
    val otherKind = stringResource(MR.strings.glossary_kind_none)
    LazyColumn(Modifier.fillMaxSize().imePadding()) {
        groups.forEach { group ->
            item(key = "kind:${group.kind}", contentType = "header") {
                Text(
                    group.kind.replaceFirstChar { it.titlecase() }.ifEmpty { otherKind },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                )
            }
            items(group.terms, key = { "term:${it.source}" }, contentType = { "term" }) { term ->
                GlossaryRow(
                    term,
                    onClick = { onEdit(term) },
                    onSetLocked = { onSetLocked(term, it) },
                    onDelete = { onDelete(term) },
                )
            }
        }
        if (groups.isEmpty()) {
            item {
                Text(stringResource(MR.strings.no_results_found), modifier = Modifier.padding(16.dp))
            }
        }
    }
}

@Composable
private fun GlossaryRow(
    term: GlossaryTerm,
    onClick: () -> Unit,
    onSetLocked: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(term.target, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (term.learned && !term.locked) {
                    stringResource(MR.strings.glossary_learned_from, term.source)
                } else {
                    term.source
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        // Only a learned name has anything to lock: the user's own entries are theirs already
        if (term.learned) {
            IconButton(onClick = { onSetLocked(!term.locked) }) {
                Icon(
                    if (term.locked) MaterialSymbols.Rounded.Lock else MaterialSymbols.Rounded.LockOpen,
                    contentDescription = stringResource(
                        if (term.locked) MR.strings.glossary_unlock else MR.strings.glossary_lock,
                    ),
                )
            }
        }
        IconButton(onClick = onDelete) {
            Icon(MaterialSymbols.Rounded.Delete, contentDescription = stringResource(MR.strings.action_delete))
        }
    }
}

@Composable
private fun GlossaryTermDialog(
    initial: GlossaryTerm,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (GlossaryTerm) -> Unit,
) {
    var source by rememberSaveable { mutableStateOf(initial.source) }
    var target by rememberSaveable { mutableStateOf(initial.target) }
    var kind by rememberSaveable { mutableStateOf(initial.kind) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (isNew) MR.strings.glossary_add else MR.strings.glossary_edit)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = source,
                    onValueChange = { source = it },
                    label = { Text(stringResource(MR.strings.glossary_source)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = target,
                    onValueChange = { target = it },
                    label = { Text(stringResource(MR.strings.glossary_target)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = kind,
                    onValueChange = { kind = it },
                    label = { Text(stringResource(MR.strings.glossary_kind)) },
                    placeholder = { Text(stringResource(MR.strings.glossary_kind_hint)) },
                    singleLine = true,
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
        confirmButton = {
            TextButton(
                // A swap needs two characters at least, as the kernel ignores a shorter term
                enabled = source.trim().length >= 2 && target.isNotBlank(),
                onClick = { onSave(initial.copy(source = source.trim(), target = target.trim(), kind = kind.trim())) },
            ) { Text(stringResource(MR.strings.action_save)) }
        },
    )
}

@Composable
private fun OwnTranslationSection(
    own: OwnTranslation,
    onPrompt: (String?) -> Unit,
    onLearnNames: (Boolean) -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    val defaultLabel = stringResource(MR.strings.translation_prompt_default, own.globalPrompt)
    Row(
        Modifier.fillMaxWidth().clickable { picking = true }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(MR.strings.pref_translation_prompt), modifier = Modifier.weight(1f))
        Text(
            own.prompts.firstOrNull { it.id == own.promptId }?.name ?: defaultLabel,
            color = MaterialTheme.colorScheme.primary,
        )
    }
    Row(
        Modifier.fillMaxWidth().clickable {
            onLearnNames(!own.learnNames)
        }.padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(MR.strings.translation_learn_names))
            Text(
                stringResource(MR.strings.translation_learn_names_summary),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = own.learnNames, onCheckedChange = null)
    }
    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            title = { Text(stringResource(MR.strings.pref_translation_prompt)) },
            text = {
                Column {
                    (listOf(null to defaultLabel) + own.prompts.map { it.id to it.name }).forEach { (id, name) ->
                        RadioItem(
                            label = name,
                            selected = id == own.promptId,
                            onClick = {
                                onPrompt(id)
                                picking = false
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { picking = false }) { Text(stringResource(MR.strings.action_close)) }
            },
        )
    }
}

/** The novel's own source language, under the section's heading, which it always shows for a novel. */
@Composable
private fun OwnLanguageRow(own: OwnLanguage, onPick: (String?) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    val defaultLabel = stringResource(MR.strings.translation_source_default, translationSourceLabel(own.global))
    Text(
        stringResource(MR.strings.translation_this_series),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
    )
    Row(
        Modifier.fillMaxWidth().clickable { picking = true }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(MR.strings.pref_translation_source_language), modifier = Modifier.weight(1f))
        Text(own.code?.let { translationSourceLabel(it) } ?: defaultLabel, color = MaterialTheme.colorScheme.primary)
    }
    if (picking) {
        val detect = stringResource(MR.strings.translation_detect)
        val languages =
            remember(detect, defaultLabel) { listOf("" to defaultLabel) + translationSourceLanguages(detect) }
        // Blank stands for following the global one, which the store keeps as null
        LanguagePickerDialog(
            MR.strings.pref_translation_source_language,
            languages,
            current = own.code.orEmpty(),
            onPick = { onPick(it.ifEmpty { null }) },
            onDismiss = { picking = false },
        )
    }
}
