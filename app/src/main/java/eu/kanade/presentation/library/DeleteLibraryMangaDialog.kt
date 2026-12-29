package eu.kanade.presentation.library

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.icerock.moko.resources.StringResource
import reikai.presentation.components.GroupedSourcesCheckbox
import reikai.presentation.components.rememberGroupedSourcesChoice
import tachiyomi.core.common.preference.CheckboxState
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun DeleteLibraryMangaDialog(
    containsLocalManga: Boolean,
    // RK: total grouped sources behind the selection when it contains a merged cover (else 0). When
    //     set, an opt-in checkbox widens the removal from the primary to all N grouped sources.
    groupedSourceCount: Int = 0,
    // RK: offers deleting the selection's translations while translation is on
    offersTranslations: Boolean = false,
    onDismissRequest: () -> Unit,
    onConfirm: (Boolean, Boolean, Boolean, Boolean) -> Unit, // RK: the fourth deletes translations
) {
    var list by remember {
        mutableStateOf(
            buildList<CheckboxState.State<StringResource>> {
                add(CheckboxState.State.None(MR.strings.manga_from_library))
                if (!containsLocalManga) {
                    add(CheckboxState.State.None(MR.strings.downloaded_chapters))
                }
                if (offersTranslations) add(CheckboxState.State.None(MR.strings.translated_chapters)) // RK
            },
        )
    }
    // RK: apply the removal to every source in a merged group, not just the primary cover; the choice
    //     and its ticked default are shared with the details heart's remove.
    val grouped = rememberGroupedSourcesChoice(groupedSourceCount)
    AlertDialog(
        onDismissRequest = onDismissRequest,
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(text = stringResource(MR.strings.action_cancel))
            }
        },
        confirmButton = {
            TextButton(
                enabled = list.any { it.isChecked },
                onClick = {
                    onDismissRequest()
                    onConfirm(
                        list[0].isChecked,
                        // RK: by label, since a local selection drops the downloads row and Translated chapters may follow
                        list.any { it.value == MR.strings.downloaded_chapters && it.isChecked },
                        grouped.removesGrouped, // RK: remove every grouped source too
                        list.any { it.value == MR.strings.translated_chapters && it.isChecked }, // RK
                    )
                },
            ) {
                Text(text = stringResource(MR.strings.action_ok))
            }
        },
        title = {
            Text(text = stringResource(MR.strings.action_remove))
        },
        text = {
            Column {
                list.forEach { state ->
                    LabeledCheckbox(
                        label = stringResource(state.value),
                        checked = state.isChecked,
                        onCheckedChange = {
                            val index = list.indexOf(state)
                            if (index != -1) {
                                val mutableList = list.toMutableList()
                                mutableList[index] = state.next() as CheckboxState.State<StringResource>
                                list = mutableList.toList()
                            }
                        },
                    )
                }
                GroupedSourcesCheckbox(grouped) // RK
                // RK -->
                if (list.any { it.value == MR.strings.downloaded_chapters && it.isChecked }) {
                    Text(stringResource(MR.strings.recovery_downloads_kept), style = MaterialTheme.typography.bodySmall)
                }
                // RK <--
            }
        },
    )
}
