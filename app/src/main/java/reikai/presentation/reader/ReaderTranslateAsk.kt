package reikai.presentation.reader

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import reikai.presentation.translate.TranslateAheadDialog
import reikai.translate.Billing
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

/**
 * The line's Translate on the open chapter: an engine that costs nothing translates it at once, and one that charges is
 * asked about first, with how many chapters after it the tap counts for ([TranslateAheadDialog]).
 */
@Composable
fun rememberTranslateAsk(translation: ReaderTranslation): () -> Unit {
    val scope = rememberCoroutineScope()
    var asking by remember { mutableStateOf<Billing?>(null) }
    asking?.let { billing ->
        TranslateAheadDialog(
            billing = billing,
            onConfirm = { more ->
                asking = null
                translation.translateAhead(billing.payees, more)
            },
            onDismissRequest = { asking = null },
        )
    }
    return {
        scope.launch {
            val billing = translation.billing()
            if (billing == null) translation.retry() else asking = billing
        }
    }
}

/** How many more chapters a tap translates as they are read, with Stop; nothing where none does. */
@Composable
fun ReaderChaptersLeft(translation: ReaderTranslation) {
    val left by translation.chaptersLeft.collectAsState(0)
    if (left == 0) return
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            pluralStringResource(MR.plurals.translation_chapters_left, left, left),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = translation::stopChaptersLeft) { Text(stringResource(MR.strings.tts_stop)) }
    }
}
