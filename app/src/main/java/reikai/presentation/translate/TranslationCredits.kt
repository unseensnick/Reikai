package reikai.presentation.translate

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import eu.kanade.presentation.more.settings.widget.PreferenceGroupHeader
import eu.kanade.presentation.more.settings.widget.TextPreferenceWidget
import reikai.translate.page.model.ModelCredit
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/** The licences screen's translation rows: About translation, then each work the page models are made from. */
fun LazyListScope.translationCredits(onAbout: () -> Unit) {
    item(key = "about-translation") {
        TextPreferenceWidget(
            title = stringResource(MR.strings.about_translation),
            subtitle = stringResource(MR.strings.about_translation_summary),
            onPreferenceClick = onAbout,
        )
    }
    item(key = "translation-models") { PreferenceGroupHeader(stringResource(MR.strings.translation_models)) }
    items(ModelCredit.fetched, key = { "model-" + it.name }) { ModelCreditRow(it) }
    item(key = "model-files") { ModelFilesRow() }
}

/** The same credits from a dialog, for the model download's ask, which also shows in the reader. */
@Composable
internal fun ModelCreditsDialog(onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.translation_models)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ModelCredit.fetched.forEach { ModelCreditRow(it) }
                ModelFilesRow()
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_close)) } },
    )
}

@Composable
private fun ModelCreditRow(credit: ModelCredit) {
    val uri = LocalUriHandler.current
    val licence = if (credit.shareAlike) {
        stringResource(MR.strings.translation_model_share_alike, credit.licence)
    } else {
        credit.licence
    }
    TextPreferenceWidget(
        title = credit.title,
        subtitle = "${credit.maker}\n$licence",
        onPreferenceClick = { uri.openUri(credit.link) },
    )
}

@Composable
private fun ModelFilesRow() {
    val uri = LocalUriHandler.current
    TextPreferenceWidget(
        title = stringResource(MR.strings.translation_model_files),
        subtitle = stringResource(MR.strings.translation_model_files_summary),
        onPreferenceClick = { uri.openUri(ModelCredit.FILES) },
    )
}
