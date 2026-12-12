package reikai.presentation.translate

import android.text.format.Formatter
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * Asks before a page models download, with how much it takes, said by [text]. The answer to a call is true when
 * nothing is missing, so the caller goes on; otherwise the dialog shows, and its Download runs [onDownload].
 */
@Composable
internal fun rememberPageModelsAsk(
    text: StringResource = MR.strings.page_models_ask,
    onDownload: () -> Unit,
): suspend (missingBytes: () -> Long) -> Boolean {
    var missing by rememberSaveable { mutableLongStateOf(0L) }
    if (missing > 0) PageModelsAskDialog(missing, text, onDismiss = { missing = 0L }, onDownload)
    return { missingBytes ->
        val needed = withIOContext { missingBytes() }
        if (needed > 0) missing = needed
        needed == 0L
    }
}

/**
 * The line and action for something waiting on page models no download is fetching: Download, asking first with
 * their size, or Retry after a [failed] download, whose size was agreed to already.
 */
@Composable
internal fun pageModelsFetch(failed: Boolean): Pair<String, Pair<StringResource, () -> Unit>> {
    val context = LocalContext.current
    val models = remember { context.appGraph.pageModels }
    val scope = rememberCoroutineScope()
    val ask = rememberPageModelsAsk { models.download() }
    return if (failed) {
        stringResource(MR.strings.page_models_failed) to (MR.strings.action_retry to { models.download() })
    } else {
        stringResource(MR.strings.page_models_missing) to
            (MR.strings.action_download to { scope.launch { if (ask(models::missingBytes)) models.download() } })
    }
}

@Composable
private fun PageModelsAskDialog(bytes: Long, text: StringResource, onDismiss: () -> Unit, onDownload: () -> Unit) {
    val context = LocalContext.current
    var credits by remember { mutableStateOf(false) }
    if (credits) ModelCreditsDialog(onDismiss = { credits = false })
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.page_models_ask_title)) },
        text = { Text(stringResource(text, Formatter.formatShortFileSize(context, bytes))) },
        dismissButton = {
            Row {
                TextButton(onClick = { credits = true }) { Text(stringResource(MR.strings.translation_model_credits)) }
                TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onDownload()
                },
            ) { Text(stringResource(MR.strings.action_download)) }
        },
    )
}
