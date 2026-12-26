package reikai.presentation.details

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import reikai.presentation.translate.engineErrorText
import reikai.presentation.translate.languageName
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStatus.Reason
import reikai.translate.creditedAs
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/** What the line's one button does, by the state it is in. */
internal enum class DetailsTranslationTap(val label: StringResource) {
    TRANSLATE(MR.strings.translation_translate),
    RETRY(MR.strings.action_retry),
    CANCEL(MR.strings.action_cancel),
    STOP(MR.strings.tts_stop),
    SHOW_ORIGINAL(MR.strings.translation_show_original),
    SHOW_TRANSLATION(MR.strings.translation_show_translation),
}

/** The one thing to do about this state; null where there is nothing to do but wait, or a setting to change. */
internal val DetailsTranslationLine.tap: DetailsTranslationTap?
    get() = when (this) {
        is DetailsTranslationLine.Untranslated, DetailsTranslationLine.Partly -> DetailsTranslationTap.TRANSLATE
        DetailsTranslationLine.Waiting -> DetailsTranslationTap.CANCEL
        is DetailsTranslationLine.Translating -> DetailsTranslationTap.STOP
        is DetailsTranslationLine.Translated -> DetailsTranslationTap.SHOW_ORIGINAL
        DetailsTranslationLine.Original -> DetailsTranslationTap.SHOW_TRANSLATION
        is DetailsTranslationLine.Failed -> when (status.reason) {
            Reason.DOWNLOADING, Reason.UNSUPPORTED_LANGUAGE, Reason.NO_ENGINE -> null
            else -> DetailsTranslationTap.RETRY
        }
    }

/** Does what [tap] says, for the line of either type's page. */
internal fun DetailsPageTranslation.onTap(tap: DetailsTranslationTap) = when (tap) {
    DetailsTranslationTap.TRANSLATE, DetailsTranslationTap.RETRY -> translate()
    DetailsTranslationTap.CANCEL -> cancelAsk()
    DetailsTranslationTap.STOP -> stop()
    DetailsTranslationTap.SHOW_ORIGINAL -> showOriginal(true)
    DetailsTranslationTap.SHOW_TRANSLATION -> showOriginal(false)
}

/** The line over a details page's description saying how it is translated, with the one thing to do about it. */
@Composable
internal fun DetailsTranslationRow(
    line: DetailsTranslationLine,
    onTap: (DetailsTranslationTap) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Row(
            modifier = Modifier.heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(line.text(), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            line.tap?.let { tap -> TextButton(onClick = { onTap(tap) }) { Text(stringResource(tap.label)) } }
        }
    }
}

@Composable
private fun DetailsTranslationLine.text(): String = when (this) {
    is DetailsTranslationLine.Untranslated -> if (from == null) {
        stringResource(MR.strings.translation_untranslated)
    } else {
        stringResource(MR.strings.translation_page_from, languageName(from))
    }
    DetailsTranslationLine.Partly -> stringResource(MR.strings.translation_page_partly)
    DetailsTranslationLine.Waiting -> stringResource(MR.strings.translation_page_waiting)
    is DetailsTranslationLine.Translating -> if (total == 0) {
        stringResource(MR.strings.translation_page_running)
    } else {
        stringResource(MR.strings.translation_page_progress, done, total)
    }
    is DetailsTranslationLine.Translated -> if (engines.isEmpty()) {
        stringResource(MR.strings.translated)
    } else {
        stringResource(
            MR.strings.translation_line_translated_by,
            creditedAs(engines.joinToString(TranslationPlanning.BILLED_TOGETHER)),
        )
    }
    DetailsTranslationLine.Original -> stringResource(MR.strings.translation_page_original)
    is DetailsTranslationLine.Failed -> status.text()
}

@Composable
private fun TranslationStatus.Original.text(): String = when (reason) {
    Reason.DOWNLOADING -> stringResource(MR.strings.translation_downloading)
    Reason.LANGUAGE_MODEL_FAILED -> stringResource(MR.strings.translation_model_failed)
    Reason.UNSUPPORTED_LANGUAGE -> stringResource(MR.strings.translation_unsupported)
    Reason.NO_ENGINE -> stringResource(MR.strings.translation_no_engine)
    else -> error?.let { stringResource(MR.strings.translation_failed_details_because, engineErrorText(it)) }
        ?: stringResource(MR.strings.translation_failed_details)
}
