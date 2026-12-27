package reikai.presentation.translate

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.translate.GlossaryName
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.glossaryNames
import reikai.domain.translate.readInto
import reikai.domain.translate.savedOver
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.RadioItem
import tachiyomi.presentation.core.i18n.stringResource

/** Spell as: a selected spelling added to one of a series' names, or as a new one. The write outlives the dialog. */
@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class SpellAsModel(
    private val glossary: GlossaryRepository,
    private val preferences: TranslationPreferences,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    /** Null until read. */
    val names: StateFlow<List<GlossaryName>?>
        field = MutableStateFlow<List<GlossaryName>?>(null)

    suspend fun load(entry: EntryId) {
        names.value = glossaryNames(shown(entry))
    }

    /** [spelling] as one of [name]'s spellings, its kind and uses taken; [name] null for a new name, [target]. */
    fun save(entry: EntryId, spelling: String, name: GlossaryName?, target: String) {
        appScope.launch {
            val held = shown(entry).firstOrNull { it.source == spelling }
            // A name whose spellings share no use still takes this one everywhere, or it would never apply
            val uses = name?.uses?.takeIf { it != 0 }
            val term = GlossaryTerm(spelling, target, name?.kind.orEmpty(), uses = uses).savedOver(held)
            // Picked by hand, so a learned spelling saved as it was is kept as the user's
            glossary.put(entry.storedType, entry.rawId, if (term.learned) term.copy(locked = true) else term)
        }
    }

    private suspend fun shown(entry: EntryId) =
        glossary.terms(entry.storedType, entry.rawId).readInto(preferences.targetOrDevice())
}

@Composable
fun SpellAsDialog(entry: EntryId, selected: String, onDismissRequest: () -> Unit) {
    val model = metroViewModel<SpellAsModel>()
    LaunchedEffect(entry) { model.load(entry) }
    val names by model.names.collectAsState()
    val spelling = selected.trim()
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    var typed by rememberSaveable { mutableStateOf("") }
    val target = picked ?: typed.trim()
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.spell_as_title, spelling)) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                names.orEmpty().filter { it.target != spelling }.forEach { name ->
                    RadioItem(label = name.target, selected = picked == name.target, onClick = { picked = name.target })
                }
                OutlinedTextField(
                    value = typed,
                    onValueChange = {
                        typed = it
                        picked = null
                    },
                    label = { Text(stringResource(MR.strings.spell_as_new)) },
                    singleLine = true,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) }
        },
        confirmButton = {
            TextButton(
                enabled = spelling.length in GlossaryTerm.MIN_SOURCE..GlossaryTerm.MAX_SOURCE && '\n' !in spelling &&
                    target.isNotBlank() && target != spelling,
                onClick = {
                    model.save(entry, spelling, names.orEmpty().firstOrNull { it.target == target }, target)
                    onDismissRequest()
                },
            ) { Text(stringResource(MR.strings.action_save)) }
        },
    )
}
