package reikai.presentation.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import reikai.novel.translate.TranslationProgress
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * The reader's dialog while a step, a pick or a reload loads. Cancel, Back and an outside tap withdraw the
 * load and leave the reader on the chapter on screen; a load that cannot be withdrawn (a manga reload, which
 * emptied its chapter first) stays up and offers Close reader instead. Open in WebView leaves the load running.
 */
@Composable
fun ReaderLoadingDialog(
    dialog: ReaderDialog.Loading,
    translation: TranslationProgress?,
    onOpenInWebView: (url: String, chapterId: Long) -> Unit,
    onCancel: () -> Unit,
    onCloseReader: () -> Unit,
) {
    val leave = if (dialog.canWithdraw) onCancel else onCloseReader
    AlertDialog(
        // A load that cannot be withdrawn stays up, so a stray tap never closes the reader
        onDismissRequest = if (dialog.canWithdraw) onCancel else ({}),
        text = {
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator()
                Text(translation?.let { translationProgressText(it) } ?: stringResource(MR.strings.loading))
            }
        },
        confirmButton = {
            TextButton(onClick = leave) {
                val label = if (dialog.canWithdraw) MR.strings.action_cancel else MR.strings.action_close_reader
                Text(stringResource(label))
            }
        },
        dismissButton = dialog.webUrl?.let { url ->
            {
                TextButton(onClick = { onOpenInWebView(url, dialog.chapterId) }) {
                    Text(stringResource(MR.strings.action_open_in_web_view))
                }
            }
        },
    )
}

/** What a chapter waiting on its translation says under the spinner, so a slow engine reads as working. */
@Composable
fun translationProgressText(progress: TranslationProgress): String =
    stringResource(MR.strings.reader_translating_progress, progress.done, progress.total)
