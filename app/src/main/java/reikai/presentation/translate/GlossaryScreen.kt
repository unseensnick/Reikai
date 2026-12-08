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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.components.RadioItem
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
    val label = stringResource(MR.strings.glossary_export)
    Surface(Modifier.fillMaxSize()) {
        GlossaryContent(
            header = {
                ownLanguage?.let { OwnLanguageRow(it, onPick = model::setSourceLanguage) }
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
            onDelete = model::delete,
            onMerge = model::merge,
            onImport = model::import,
            onExport = { context.copyToClipboard(label, model.export()) },
            onRetranslate = model::retranslate,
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
    /** Characters an AI engine learned that the character sheet does not hold, offered to it in one review. */
    characterOffers: List<GlossaryName> = emptyList(),
    onAnswerCharacterOffers: (offered: List<GlossaryName>, add: List<GlossaryName>) -> Unit = { _, _ -> },
) {
    // The name being edited, its old self null for a new one; null with no dialog open
    var editing by remember { mutableStateOf<Pair<GlossaryName?, GlossaryName>?>(null) }
    var confirmingRetranslate by rememberSaveable { mutableStateOf(false) }
    var importing by rememberSaveable { mutableStateOf(false) }
    var merging by rememberSaveable { mutableStateOf(false) }
    var reviewingCharacters by rememberSaveable { mutableStateOf(false) }
    // Picked names by their spelling, so a reload keeps the pick
    var picked by remember { mutableStateOf(listOf<String>()) }
    val names = groups.flatMap { it.names }
    val pickedNames = names.filter { it.target in picked }
    Column(Modifier.fillMaxSize()) {
        AppBar(
            title = stringResource(MR.strings.action_translation),
            navigateUp = onClose,
            actions = {
                IconButton(onClick = { editing = null to GlossaryName("", emptyList()) }) {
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
                    characterOffers = characterOffers.size,
                    onReviewCharacters = { reviewingCharacters = true },
                    proposals = proposals,
                    onMergeProposal = { onMerge(it.into, listOf(it.from)) },
                    onKeepApart = onKeepApart,
                    groups = groups,
                    picked = picked,
                    onClick = { name ->
                        if (picked.isEmpty()) {
                            editing = name to name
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
    editing?.let { (old, initial) ->
        NameDialog(
            initial = initial,
            isNew = old == null,
            onDismiss = { editing = null },
            onSave = {
                onSave(old, it)
                editing = null
            },
            onDelete = {
                onDelete(initial)
                editing = null
            }.takeIf { old != null },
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
    // Offers answered elsewhere close the review, so a later offer does not open it unasked
    LaunchedEffect(characterOffers.isEmpty()) { if (characterOffers.isEmpty()) reviewingCharacters = false }
    if (reviewingCharacters && characterOffers.isNotEmpty()) {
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
    onSave: (NameDraft) -> Unit,
    onDelete: (() -> Unit)?,
) {
    var target by rememberSaveable { mutableStateOf(initial.target) }
    var kind by rememberSaveable { mutableStateOf(initial.kind) }
    var uses by rememberSaveable { mutableStateOf(initial.uses) }
    var sources by remember { mutableStateOf(initial.spellings.map { it.source }) }
    var locked by remember { mutableStateOf(initial.spellings.filter { it.locked }.map { it.source }.toSet()) }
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
                onClick = { onSave(NameDraft(target, kind, uses, all, locked)) },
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
    val off = stringResource(MR.strings.off)
    val improveTitle = stringResource(MR.strings.improve_language, readingLanguageName(own.language))
    val improveDefault = stringResource(MR.strings.translation_prompt_default, own.globalImprove ?: off)
    val wording = own.rewrites.firstOrNull { it.id == own.improveWording }?.name.orEmpty()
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
    Row(
        Modifier.fillMaxWidth().clickable { pickingImprove = true }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(improveTitle, modifier = Modifier.weight(1f))
        Text(
            when (own.improve) {
                null -> improveDefault
                false -> off
                true -> wording
            },
            color = MaterialTheme.colorScheme.primary,
        )
    }
    if (pickingImprove) {
        // Default and Off, then each rewrite prompt, which turns Improve on with that wording
        val choices = listOf(Triple(null, null, improveDefault), Triple(null, false, off)) +
            own.rewrites.map { Triple(it.id, true, it.name) }
        AlertDialog(
            onDismissRequest = { pickingImprove = false },
            title = { Text(improveTitle) },
            text = {
                Column {
                    choices.forEach { (id, on, name) ->
                        RadioItem(
                            label = name,
                            selected = on == own.improve && (on != true || id == own.improveWording),
                            onClick = {
                                onImprove(id, on)
                                pickingImprove = false
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickingImprove = false }) { Text(stringResource(MR.strings.action_close)) }
            },
        )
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
