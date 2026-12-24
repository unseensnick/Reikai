package reikai.presentation.translate

import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.AppBarActions
import eu.kanade.tachiyomi.util.system.copyToClipboard
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Add
import mihon.icons.materialsymbols.rounded.Close
import mihon.icons.materialsymbols.rounded.Lock
import mihon.icons.materialsymbols.rounded.LockOpen
import reikai.domain.entry.EntryId
import reikai.domain.translate.GlossaryName
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.GlossaryUses
import reikai.domain.translate.MergeProposal
import reikai.presentation.components.showUndo
import reikai.translate.page.RegionKind
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.RadioItem
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.util.selectedBackground

/** An entry's names list, opened from its details page for the member it shows. */
@Serializable
data class GlossaryRoute(val entry: EntryId) : NavKey

@Composable
fun GlossaryScreen(entry: EntryId) {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val model = assistedMetroViewModel<GlossaryModel, GlossaryModel.Factory> { create(entry) }
    val terms by model.terms.collectAsState()
    val groups by model.groups.collectAsState()
    val proposals by model.proposals.collectAsState()
    val characterOffers by model.characterOffers.collectAsState()
    val query by model.query.collectAsState()
    val own by model.own.collectAsState()
    val ownLanguage by model.ownLanguage.collectAsState()
    val ownKinds by model.ownKinds.collectAsState()
    val label = stringResource(MR.strings.glossary_export)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    Scaffold(snackbarHost = { SnackbarHost(hostState = snackbarHostState) }) {
        GlossaryContent(
            header = {
                ownLanguage?.let { OwnLanguageRow(it, onPick = model::setSourceLanguage) }
                ownKinds?.let { OwnKindsRow(it, onSave = model::setPageKinds) }
                own?.let {
                    OwnTranslationSection(
                        it,
                        onPrompt = model::setPrompt,
                        onLearnNames = model::setLearnNames,
                        onImprove = model::setImprove,
                    )
                }
            },
            loaded = terms != null,
            isEmpty = terms.isNullOrEmpty(),
            groups = groups,
            query = query,
            onSearch = model::search,
            onSave = model::save,
            onDelete = { name ->
                model.delete(name)
                scope.launch {
                    val message = context.stringResource(MR.strings.name_deleted, name.target)
                    if (snackbarHostState.showUndo(context, message)) model.undelete(name)
                }
            },
            onMerge = model::merge,
            onImport = model::import,
            onExport = { context.copyToClipboard(label, model.export()) },
            onRetranslate = {
                scope.launch {
                    if (!model.retranslate()) {
                        snackbarHostState.showSnackbar(context.stringResource(MR.strings.translation_start_failed))
                    }
                }
            },
            onClose = navigator::pop,
            proposals = proposals,
            onKeepApart = model::keepApart,
            characterOffers = characterOffers,
            onAnswerCharacterOffers = model::answerCharacterOffers,
        )
    }
}

@Composable
fun GlossaryContent(
    loaded: Boolean,
    isEmpty: Boolean,
    groups: List<NameGroup>,
    query: String,
    onSearch: (String) -> Unit,
    onSave: (old: GlossaryName?, draft: NameDraft) -> Unit,
    onDelete: (GlossaryName) -> Unit,
    onMerge: (into: GlossaryName, from: List<GlossaryName>) -> Unit,
    onImport: (String) -> Unit,
    onExport: () -> Unit,
    onRetranslate: () -> Unit,
    onClose: () -> Unit,
    /** The series' own translation settings, above its names. */
    header: @Composable () -> Unit = {},
    /** Learned names that look like the user's own, each offered as a merge above the names. */
    proposals: List<MergeProposal> = emptyList(),
    onKeepApart: (GlossaryName) -> Unit = {},
    /** Characters an AI engine learned that the character sheet lacks, offered in one review; null until read. */
    characterOffers: List<GlossaryName>? = emptyList(),
    onAnswerCharacterOffers: (offered: List<GlossaryName>, add: List<GlossaryName>) -> Unit = { _, _ -> },
) {
    // The name being edited by its spelling, read from the list as drawn, so a rotation keeps the dialog
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var addingName by rememberSaveable { mutableStateOf(false) }
    var confirmingRetranslate by rememberSaveable { mutableStateOf(false) }
    var importing by rememberSaveable { mutableStateOf(false) }
    var merging by rememberSaveable { mutableStateOf(false) }
    var reviewingCharacters by rememberSaveable { mutableStateOf(false) }
    // Picked names by their spelling, so a reload keeps the pick
    var picked by rememberSaveable { mutableStateOf(listOf<String>()) }
    val names = groups.flatMap { it.names }
    val pickedNames = names.filter { it.target in picked }
    val edited = editing?.let { target -> names.firstOrNull { it.target == target } }
    Column(Modifier.fillMaxSize()) {
        AppBar(
            title = stringResource(MR.strings.action_translation),
            navigateUp = onClose,
            actions = {
                IconButton(onClick = { addingName = true }) {
                    Icon(MaterialSymbols.Rounded.Add, contentDescription = stringResource(MR.strings.glossary_add))
                }
                AppBarActions(
                    listOf(
                        AppBar.OverflowAction(stringResource(MR.strings.glossary_import), onClick = {
                            importing = true
                        }),
                        AppBar.OverflowAction(stringResource(MR.strings.glossary_export), onClick = onExport),
                        AppBar.OverflowAction(
                            stringResource(MR.strings.action_retranslate_series),
                            onClick = { confirmingRetranslate = true },
                        ),
                    ),
                )
            },
            actionModeCounter = pickedNames.size,
            onCancelActionMode = { picked = emptyList() },
            actionModeActions = {
                if (pickedNames.size >= 2) {
                    TextButton(onClick = { merging = true }) { Text(stringResource(MR.strings.action_merge)) }
                }
            },
        )
        header()
        when {
            !loaded -> Unit
            isEmpty -> EmptyScreen(MR.strings.glossary_none)
            else -> {
                OutlinedTextField(
                    value = query,
                    // A pick the new search hides would drop out of a merge unseen
                    onValueChange = {
                        picked = emptyList()
                        onSearch(it)
                    },
                    placeholder = { Text(stringResource(MR.strings.glossary_search)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                )
                NameList(
                    characterOffers = characterOffers?.size ?: 0,
                    onReviewCharacters = { reviewingCharacters = true },
                    proposals = proposals,
                    onMergeProposal = { onMerge(it.into, listOf(it.from)) },
                    onKeepApart = onKeepApart,
                    groups = groups,
                    picked = picked,
                    onClick = { name ->
                        if (picked.isEmpty()) {
                            editing = name.target
                        } else {
                            picked = picked.toggled(name.target)
                        }
                    },
                    onLongClick = { picked = picked.toggled(it.target) },
                    showsMergeHint = names.size >= 2 && picked.isEmpty(),
                )
            }
        }
    }
    if (addingName || edited != null) {
        val close = {
            editing = null
            addingName = false
        }
        NameDialog(
            initial = edited ?: GlossaryName("", emptyList()),
            isNew = edited == null,
            onDismiss = close,
            onSave = { shown, draft ->
                // Only the spellings the dialog showed can be removed: one learned while it was open is kept
                onSave(
                    edited?.let { name ->
                        name.copy(spellings = name.spellings.filter { it.source in shown })
                    },
                    draft,
                )
                close()
            },
            onDelete = edited?.let {
                {
                    onDelete(it)
                    close()
                }
            },
        )
    }
    if (merging && pickedNames.size >= 2) {
        MergeDialog(
            names = pickedNames,
            onDismiss = { merging = false },
            onPick = { into ->
                onMerge(into, pickedNames)
                merging = false
                picked = emptyList()
            },
        )
    }
    // Offers answered elsewhere close the review, so a later offer does not open it unasked. Not while they are
    // still unread, or a review restored after the process died would close before its offers load
    val noOffers = characterOffers?.isEmpty() == true
    LaunchedEffect(noOffers) { if (noOffers) reviewingCharacters = false }
    if (reviewingCharacters && !characterOffers.isNullOrEmpty()) {
        CharacterOffersDialog(
            offered = characterOffers,
            onDismiss = { reviewingCharacters = false },
            onAnswer = { add ->
                onAnswerCharacterOffers(characterOffers, add)
                reviewingCharacters = false
            },
        )
    }
    if (importing) {
        ImportDialog(
            onDismiss = { importing = false },
            onImport = {
                onImport(it)
                importing = false
            },
        )
    }
    if (confirmingRetranslate) {
        AlertDialog(
            onDismissRequest = { confirmingRetranslate = false },
            title = { Text(stringResource(MR.strings.action_retranslate_series)) },
            text = { Text(stringResource(MR.strings.retranslate_series_confirm)) },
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

private fun List<String>.toggled(target: String) = if (target in this) this - target else this + target

@Composable
private fun NameList(
    characterOffers: Int,
    onReviewCharacters: () -> Unit,
    proposals: List<MergeProposal>,
    onMergeProposal: (MergeProposal) -> Unit,
    onKeepApart: (GlossaryName) -> Unit,
    groups: List<NameGroup>,
    picked: List<String>,
    onClick: (GlossaryName) -> Unit,
    onLongClick: (GlossaryName) -> Unit,
    showsMergeHint: Boolean,
) {
    val otherKind = stringResource(MR.strings.glossary_kind_none)
    LazyColumn(Modifier.fillMaxSize().imePadding()) {
        if (characterOffers > 0) {
            item(key = "character-offers", contentType = "proposal") {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        pluralStringResource(MR.plurals.glossary_character_offers, characterOffers, characterOffers),
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onReviewCharacters) { Text(stringResource(MR.strings.action_review)) }
                }
            }
        }
        items(proposals, key = { "proposal:${it.from.target}" }, contentType = { "proposal" }) { proposal ->
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(MR.strings.glossary_looks_like, proposal.from.target, proposal.into.target),
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onKeepApart(proposal.from) }) {
                    Text(stringResource(MR.strings.glossary_keep_apart))
                }
                TextButton(onClick = { onMergeProposal(proposal) }) { Text(stringResource(MR.strings.action_merge)) }
            }
        }
        groups.forEach { group ->
            item(key = "kind:${group.kind}", contentType = "header") {
                Text(
                    group.kind.replaceFirstChar { it.titlecase() }.ifEmpty { otherKind },
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
                )
            }
            items(group.names, key = { "name:${it.target}" }, contentType = { "name" }) { name ->
                NameRow(
                    name,
                    isPicked = name.target in picked,
                    onClick = { onClick(name) },
                    onLongClick = { onLongClick(name) },
                )
            }
        }
        if (groups.isEmpty()) {
            item {
                Text(stringResource(MR.strings.no_results_found), modifier = Modifier.padding(16.dp))
            }
        } else if (showsMergeHint) {
            item(key = "hint", contentType = "hint") {
                Text(
                    stringResource(MR.strings.glossary_merge_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }
}

@Composable
private fun NameRow(name: GlossaryName, isPicked: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    val spellings = name.spellings.map { it.shown() }.joinToString()
    Column(
        Modifier
            .fillMaxWidth()
            .selectedBackground(isPicked)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(name.target, style = MaterialTheme.typography.bodyLarge)
        Text(
            stringResource(MR.strings.glossary_matches, spellings),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A spelling as the list shows it, marked while it is a learned name the user has not kept. */
@Composable
private fun GlossaryTerm.shown(): String =
    if (learned && !locked) stringResource(MR.strings.glossary_learned, source) else source

@Composable
private fun NameDialog(
    initial: GlossaryName,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (shown: List<String>, NameDraft) -> Unit,
    onDelete: (() -> Unit)?,
) {
    // The spellings as the dialog opened, kept through a rotation
    val shown by rememberSaveable { mutableStateOf(initial.spellings.map { it.source }) }
    var target by rememberSaveable { mutableStateOf(initial.target) }
    var kind by rememberSaveable { mutableStateOf(initial.kind) }
    var uses by rememberSaveable { mutableStateOf(initial.uses) }
    var sources by rememberSaveable { mutableStateOf(initial.spellings.map { it.source }) }
    var locked by rememberSaveable { mutableStateOf(initial.spellings.filter { it.locked }.map { it.source }.toSet()) }
    var adding by rememberSaveable { mutableStateOf("") }
    val learned = initial.spellings.filter { it.learned }.map { it.source }.toSet()
    // A spelling typed but not yet added is saved too
    val all = (sources + adding.trim()).filter { it.length >= GlossaryTerm.MIN_SOURCE }.distinct()
    fun add() {
        if (adding.trim().length >= GlossaryTerm.MIN_SOURCE) sources = (sources + adding.trim()).distinct()
        adding = ""
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (isNew) MR.strings.glossary_add else MR.strings.glossary_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                Text(
                    stringResource(MR.strings.glossary_spellings),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                sources.forEach { source ->
                    SpellingRow(
                        source = source,
                        isLearned = source in learned,
                        isLocked = source in locked,
                        onLock = { locked = if (it) locked + source else locked - source },
                        onRemove = { sources = sources - source },
                    )
                }
                OutlinedTextField(
                    value = adding,
                    onValueChange = { adding = it },
                    placeholder = { Text(stringResource(MR.strings.glossary_add_spelling)) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { add() }),
                    trailingIcon = {
                        IconButton(onClick = ::add) {
                            Icon(
                                MaterialSymbols.Rounded.Add,
                                contentDescription = stringResource(MR.strings.glossary_add_spelling),
                            )
                        }
                    },
                )
                Text(
                    stringResource(MR.strings.glossary_uses),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                listOf(
                    GlossaryUses.SWAP to MR.strings.glossary_use_swap,
                    GlossaryUses.KEEP to MR.strings.glossary_use_keep,
                    GlossaryUses.SHOWN to MR.strings.glossary_use_shown,
                ).forEach { (use, label) ->
                    LabeledCheckbox(
                        label = stringResource(label),
                        checked = GlossaryUses.has(uses, use),
                        onCheckedChange = { uses = GlossaryUses.with(uses, use, it) },
                    )
                }
            }
        },
        dismissButton = {
            Row {
                onDelete?.let { TextButton(onClick = it) { Text(stringResource(MR.strings.action_delete)) } }
                TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = target.isNotBlank() && all.isNotEmpty(),
                onClick = { onSave(shown, NameDraft(target, kind, uses, all, locked)) },
            ) { Text(stringResource(MR.strings.action_save)) }
        },
    )
}

@Composable
private fun SpellingRow(
    source: String,
    isLearned: Boolean,
    isLocked: Boolean,
    onLock: (Boolean) -> Unit,
    onRemove: () -> Unit,
) {
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (isLearned && !isLocked) stringResource(MR.strings.glossary_learned, source) else source,
            modifier = Modifier.weight(1f),
        )
        // Only a learned name has anything to lock: the user's own spellings are theirs already
        if (isLearned) {
            IconButton(onClick = { onLock(!isLocked) }) {
                Icon(
                    if (isLocked) MaterialSymbols.Rounded.Lock else MaterialSymbols.Rounded.LockOpen,
                    contentDescription = stringResource(
                        if (isLocked) MR.strings.glossary_unlock else MR.strings.glossary_lock,
                    ),
                )
            }
        }
        IconButton(onClick = onRemove) {
            Icon(MaterialSymbols.Rounded.Close, contentDescription = stringResource(MR.strings.action_remove))
        }
    }
}

@Composable
private fun MergeDialog(names: List<GlossaryName>, onDismiss: () -> Unit, onPick: (GlossaryName) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.glossary_merge_keep)) },
        text = {
            Column {
                names.forEach { name -> RadioItem(label = name.target, selected = false, onClick = { onPick(name) }) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

@Composable
private fun ImportDialog(onDismiss: () -> Unit, onImport: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.glossary_import)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text(stringResource(MR.strings.glossary_import_hint)) },
                minLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
        confirmButton = {
            TextButton(enabled = text.isNotBlank(), onClick = { onImport(text) }) {
                Text(stringResource(MR.strings.local_import_start))
            }
        },
    )
}

@Composable
private fun OwnTranslationSection(
    own: OwnTranslation,
    onPrompt: (String?) -> Unit,
    onLearnNames: (Boolean) -> Unit,
    onImprove: (promptId: String?, on: Boolean?) -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    var pickingImprove by remember { mutableStateOf(false) }
    val promptTitle = stringResource(MR.strings.pref_translation_prompt)
    val improveTitle = stringResource(MR.strings.improve_language, readingLanguageName(own.language))
    Row(
        Modifier.fillMaxWidth().clickable { picking = true }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(promptTitle, modifier = Modifier.weight(1f))
        Text(own.prompt.label(), color = MaterialTheme.colorScheme.primary)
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
    if (own.improves) {
        Row(
            Modifier.fillMaxWidth().clickable { pickingImprove = true }.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(improveTitle, modifier = Modifier.weight(1f))
            Text(own.improve.label(), color = MaterialTheme.colorScheme.primary)
        }
    }
    if (pickingImprove) {
        OwnChoiceDialog(
            improveTitle,
            own.improveChoices,
            onPick = { onImprove(it.promptId, it.on) },
            onDismiss = { pickingImprove = false },
        )
    }
    if (picking) {
        OwnChoiceDialog(
            promptTitle,
            own.promptChoices,
            onPick = { onPrompt(it.promptId) },
            onDismiss = { picking = false },
        )
    }
}

/** [choices] in the scrolling picker, keyed by place, since two rows (Default and Off) carry no prompt. */
@Composable
private fun OwnChoiceDialog(
    title: String,
    choices: List<OwnChoice>,
    onPick: (OwnChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    PickerDialog(
        title,
        choices.mapIndexed { at, choice -> at.toString() to choice.shown.label() },
        current = choices.indexOfFirst { it.selected }.toString(),
        onPick = { onPick(choices[it.toInt()]) },
        onDismiss = onDismiss,
    )
}

@Composable
private fun OwnAnswer.label(): String {
    val named = name ?: stringResource(MR.strings.off)
    return if (follows) stringResource(MR.strings.translation_prompt_default, named) else named
}

/** The series' own source language, under the section's heading, which it always shows. */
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
        PickerDialog(
            stringResource(MR.strings.pref_translation_source_language),
            languages,
            current = own.code.orEmpty(),
            onPick = { onPick(it.ifEmpty { null }) },
            onDismiss = { picking = false },
        )
    }
}

/** A manga series' own kinds of page text, Default following the global Text to translate. */
@Composable
private fun OwnKindsRow(own: OwnKinds, onSave: (Set<RegionKind>?) -> Unit) {
    var picking by rememberSaveable { mutableStateOf(false) }
    val labels = pageKindLabels()
    val none = stringResource(MR.strings.page_kinds_none)
    val shown = { kinds: Set<RegionKind> -> labels.filterKeys { it in kinds }.values.joinToString().ifEmpty { none } }
    val defaultLabel = stringResource(MR.strings.translation_prompt_default, shown(own.global))
    val title = stringResource(MR.strings.pref_page_kinds)
    // The kinds as a line under the title, since four of them do not fit beside it
    Column(Modifier.fillMaxWidth().clickable { picking = true }.padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(title)
        Text(own.kinds?.let(shown) ?: defaultLabel, color = MaterialTheme.colorScheme.primary)
    }
    if (picking) {
        // By name, so a rotation keeps the draft; ticking a kind while Default is ticked starts from the global ones
        var follows by rememberSaveable { mutableStateOf(own.kinds == null) }
        var draft by rememberSaveable { mutableStateOf((own.kinds ?: own.global).map { it.name }) }
        val ticked = if (follows) own.global.map { it.name } else draft
        val close = { picking = false }
        AlertDialog(
            onDismissRequest = close,
            title = { Text(title) },
            text = {
                Column {
                    LabeledCheckbox(
                        label = defaultLabel,
                        checked = follows,
                        onCheckedChange = {
                            if (!it) draft = ticked
                            follows = it
                        },
                    )
                    labels.forEach { (kind, label) ->
                        LabeledCheckbox(
                            label = label,
                            checked = kind.name in ticked,
                            onCheckedChange = {
                                draft = ticked.toggled(kind.name)
                                follows = false
                            },
                        )
                    }
                }
            },
            dismissButton = { TextButton(onClick = close) { Text(stringResource(MR.strings.action_cancel)) } },
            confirmButton = {
                TextButton(
                    onClick = {
                        onSave(if (follows) null else RegionKind.named(draft))
                        close()
                    },
                ) { Text(stringResource(MR.strings.action_save)) }
            },
        )
    }
}

/** Each offered character with a box, ticked; Add puts the ticked ones on the sheet and turns the rest down. */
@Composable
private fun CharacterOffersDialog(
    offered: List<GlossaryName>,
    onDismiss: () -> Unit,
    onAnswer: (add: List<GlossaryName>) -> Unit,
) {
    var unticked by rememberSaveable { mutableStateOf(listOf<String>()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.glossary_character_offers_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                offered.forEach { name ->
                    LabeledCheckbox(
                        label = name.target,
                        checked = name.target !in unticked,
                        onCheckedChange = { unticked = unticked.toggled(name.target) },
                    )
                }
                Text(
                    stringResource(MR.strings.glossary_character_offers_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
        confirmButton = {
            TextButton(onClick = { onAnswer(offered.filterNot { it.target in unticked }) }) {
                Text(stringResource(MR.strings.action_add))
            }
        },
    )
}
