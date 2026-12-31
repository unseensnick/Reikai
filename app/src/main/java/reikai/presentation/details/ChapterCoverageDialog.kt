package reikai.presentation.details

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import reikai.domain.chapter.ChapterCoverage
import reikai.domain.chapter.CoverageEdit
import reikai.domain.chapter.chapterCoverage
import reikai.util.asciiDecimal
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

// no ViewModel: pure UI, no async state.
@Composable
internal fun ChapterCoverageDialog(
    edit: CoverageEdit?,
    onDismissRequest: () -> Unit,
    onSave: (CoverageEdit, ChapterCoverage?) -> Unit,
) {
    if (edit == null) {
        AlertDialog(
            onDismissRequest = onDismissRequest,
            text = { Text(stringResource(MR.strings.chapter_coverage_failed)) },
            confirmButton = {
                TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_close)) }
            },
        )
        return
    }
    val prior = edit.coverage
    val span = prior?.takeIf { it.first != it.last }
    var combined by rememberSaveable(edit.key) { mutableStateOf(span != null) }
    var first by rememberSaveable(edit.key) { mutableStateOf(prior?.first?.toString().orEmpty()) }
    var last by rememberSaveable(edit.key) { mutableStateOf(span?.last?.toString().orEmpty()) }
    var part by rememberSaveable(edit.key) {
        mutableStateOf(prior?.takeIf { it.total > 1 }?.part?.toString().orEmpty())
    }
    var total by rememberSaveable(edit.key) {
        mutableStateOf(prior?.takeIf { it.total > 1 }?.total?.toString().orEmpty())
    }
    val value = chapterCoverage(if (combined) "$first:$last:1:1" else "$first:$first:$part:$total")

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.action_chapter_coverage)) },
        confirmButton = {
            TextButton(enabled = value != null && value != prior, onClick = { onSave(edit, checkNotNull(value)) }) {
                Text(stringResource(MR.strings.action_save))
            }
        },
        dismissButton = {
            FlowRow {
                if (prior != null) {
                    TextButton(onClick = { onSave(edit, null) }) { Text(stringResource(MR.strings.action_reset)) }
                }
                TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_cancel)) }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(edit.name, style = MaterialTheme.typography.bodyMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !combined,
                        onClick = { combined = false },
                        label = { Text(stringResource(MR.strings.chapter_coverage_part)) },
                    )
                    FilterChip(
                        selected = combined,
                        onClick = { combined = true },
                        label = { Text(stringResource(MR.strings.chapter_coverage_range)) },
                    )
                }
                if (combined) {
                    CoverageField(MR.strings.chapter_coverage_first, first) { first = it }
                    CoverageField(MR.strings.last_chapter_number, last) { last = it }
                } else {
                    CoverageField(MR.strings.show_chapter_number, first) { first = it }
                    CoverageField(MR.strings.chapter_coverage_index, part) { part = it }
                    CoverageField(MR.strings.chapter_coverage_count, total) { total = it }
                }
            }
        },
    )
}

@Composable
private fun CoverageField(label: StringResource, value: String, change: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { text ->
            if (text.length <= 7 && text.all(Char::isDigit)) {
                change(asciiDecimal(text).let { it.toIntOrNull()?.toString().orEmpty() })
            }
        },
        label = { Text(stringResource(label)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}
