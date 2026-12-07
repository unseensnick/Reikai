package reikai.presentation.reader

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import reikai.novel.translate.TranslationProgress
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * How far a chapter's pages are translated while it is read: a thin bar over the page while the menu is hidden,
 * with its count under the translation line while it shows ([labelled]).
 */
@Composable
fun ReaderTranslationStrip(progress: TranslationProgress, labelled: Boolean, modifier: Modifier = Modifier) {
    val fraction = if (progress.total > 0) progress.done.toFloat() / progress.total else 0f
    if (!labelled) {
        LinearProgressIndicator(progress = { fraction }, modifier = modifier.fillMaxWidth().height(2.dp))
        return
    }
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(
            stringResource(MR.strings.translation_pages_progress, progress.done, progress.total),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
    }
}
