package reikai.presentation.details

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/** Warns that [sourceName]'s chapters may be matched wrongly, and opens where another source can be put first. */
@Composable
internal fun MismatchedSourceWarning(sourceName: String, onManageSources: () -> Unit, onDismiss: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Text(
            text = stringResource(MR.strings.merge_source_numbers_differ, sourceName),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 8.dp),
        )
        FlowRow {
            TextButton(onClick = onManageSources) { Text(text = stringResource(MR.strings.action_manage_sources)) }
            TextButton(onClick = onDismiss) { Text(text = stringResource(MR.strings.action_dismiss)) }
        }
    }
}
