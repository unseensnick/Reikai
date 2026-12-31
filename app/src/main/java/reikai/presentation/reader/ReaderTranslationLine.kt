package reikai.presentation.reader

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import mihon.app.di.appGraph
import org.jsoup.Jsoup
import reikai.domain.translate.ImproveEnglish
import reikai.presentation.translate.TranslationLanguageDialog
import reikai.presentation.translate.engineErrorText
import reikai.presentation.translate.languageName
import reikai.presentation.translate.pageModelsFetch
import reikai.presentation.translate.readingLanguageName
import reikai.translate.ChapterTranslationService
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStatus.Reason
import reikai.translate.creditedAs
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

/**
 * The line under the reader's top bar saying how the open chapter is shown: translated, with Show original, or as
 * its original with why and a way to translate it. Nothing is drawn for a chapter translation never touched.
 */
@Composable
fun ReaderTranslationLine(
    status: TranslationStatus,
    ownTranslation: Boolean?,
    targetLanguage: String,
    onPickLanguage: (String) -> Unit,
    onShowOriginal: () -> Unit,
    onTranslate: () -> Unit,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
    /** Translate on a chapter nobody asked for yet, which an engine that charges asks about first. */
    onAsk: () -> Unit = onRetry,
    /** The chapter's Improve settings, null where they cannot be set. */
    improveEnglish: ImproveEnglish.Menu? = null,
    onImproveEnglish: (ImproveEnglish.Scope, Boolean?) -> Unit = { _, _ -> },
) {
    var picking by rememberSaveable { mutableStateOf(false) }
    var improving by rememberSaveable { mutableStateOf(false) }
    if (picking) TranslationLanguageDialog(targetLanguage, onPick = onPickLanguage, onDismiss = { picking = false })
    val language = readingLanguageName(targetLanguage)
    if (improving && improveEnglish != null) {
        ImproveDialog(language, improveEnglish, onSet = onImproveEnglish, onDismiss = { improving = false })
    }
    val improve = improveEnglish?.let { { improving = true } }
    val (text, action) = when (status) {
        // A reader that read whatever language the page held names no language
        is TranslationStatus.Translated -> if (status.from == ChapterTranslationService.AUTO) {
            stringResource(MR.strings.translation_line_translated_by, creditedAs(status.engine))
        } else {
            stringResource(
                MR.strings.translation_line_translated,
                languageName(status.from),
                creditedAs(status.engine),
            )
        }.let { line ->
            if (status.spots == 0) {
                line
            } else {
                pluralStringResource(MR.plurals.translation_line_spots, status.spots, line, status.spots)
            }
        } to (MR.strings.translation_show_original to onShowOriginal)
        is TranslationStatus.Polished ->
            stringResource(MR.strings.translation_line_polished, creditedAs(status.engine)) to
                (MR.strings.translation_show_original to onShowOriginal)
        // Already in the reading language, which an AI engine could improve
        TranslationStatus.AsWritten -> if (improve != null) {
            stringResource(MR.strings.translation_as_written) to null
        } else {
            return
        }
        TranslationStatus.NoText -> return
        TranslationStatus.Off ->
            // A series set to show its original says so, so it can be translated again from here
            if (ownTranslation == false) {
                stringResource(MR.strings.translation_untranslated) to (MR.strings.translation_translate to onTranslate)
            } else {
                return
            }
        is TranslationStatus.Original -> when (status.reason) {
            Reason.ENGINE_FAILED -> status.error.let { error ->
                if (error == null) {
                    stringResource(MR.strings.translation_failed)
                } else {
                    stringResource(MR.strings.translation_failed_because, engineErrorText(error))
                }
            } to
                (MR.strings.action_retry to onRetry)
            Reason.INCOMPLETE -> stringResource(MR.strings.translation_incomplete) to
                (MR.strings.action_retry to onRetry)
            Reason.NO_ENGINE -> stringResource(MR.strings.translation_no_engine) to null
            Reason.DOWNLOADING -> stringResource(MR.strings.translation_downloading) to null
            Reason.MODELS_MISSING -> pageModelsFetch(failed = false)
            Reason.MODELS_FAILED -> pageModelsFetch(failed = true)
            Reason.CLASSIC_RENDERER -> stringResource(MR.strings.translation_needs_high_quality_renderer) to null
            Reason.RENDERER_FAILED -> stringResource(MR.strings.translation_renderer_failed) to null
            Reason.LANGUAGE_MODEL_FAILED -> languageModelRetry(onRetry)
            Reason.UNSUPPORTED_LANGUAGE -> stringResource(MR.strings.translation_unsupported) to
                (MR.strings.translation_change_language to { picking = true })
            // Change language picks the one translated into, which would not help here
            Reason.UNREADABLE_LANGUAGE -> stringResource(MR.strings.translation_page_language_unsupported) to null
            Reason.CHECKING -> return
            Reason.NOT_ASKED, Reason.STOPPED -> stringResource(
                if (status.partly && !status.barely) {
                    MR.strings.translation_partly
                } else {
                    MR.strings.translation_untranslated
                },
            ) to (MR.strings.translation_translate to onAsk)
        }
    }
    Row(
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        action?.let { (label, onClick) -> TextButton(onClick = onClick) { Text(stringResource(label)) } }
        if (improve != null && (status == TranslationStatus.AsWritten || status is TranslationStatus.Polished)) {
            TextButton(onClick = improve) { Text(stringResource(MR.strings.improve_language, language)) }
        }
    }
}

/**
 * The line for a language model whose download failed: Retry lets the engine fetch it again, then asks for the
 * chapter, which starts that fetch. The engines are read only here, so a line never in this state needs no graph.
 */
@Composable
private fun languageModelRetry(onRetry: () -> Unit): Pair<String, Pair<StringResource, () -> Unit>> {
    val context = LocalContext.current
    val engines = remember { context.appGraph.translationEngines }
    return stringResource(MR.strings.translation_model_failed) to (
        MR.strings.action_retry to {
            engines.retryModels()
            onRetry()
        }
        )
}

/** Improve [language] for the chapter on screen, its scanlation group and its series, each On, Off or Default. */
@Composable
private fun ImproveDialog(
    language: String,
    menu: ImproveEnglish.Menu,
    onSet: (ImproveEnglish.Scope, Boolean?) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.improve_language, language)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ImproveRow(stringResource(MR.strings.improve_this_chapter), menu.chapter) {
                    onSet(ImproveEnglish.Scope.Chapter(menu.chapterUrl), it)
                }
                menu.group?.let { group ->
                    ImproveRow(stringResource(MR.strings.improve_group, group), menu.groupOn) {
                        onSet(ImproveEnglish.Scope.Group(group), it)
                    }
                }
                ImproveRow(stringResource(MR.strings.improve_this_series), menu.series) {
                    onSet(ImproveEnglish.Scope.Series, it)
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_close)) } },
    )
}

@Composable
private fun ImproveRow(label: String, value: Boolean?, onPick: (Boolean?) -> Unit) {
    Column {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(true to MR.strings.on, false to MR.strings.off, null to MR.strings.label_default)
                .forEach { (choice, name) ->
                    FilterChip(
                        selected = value == choice,
                        onClick = { onPick(choice) },
                        label = { Text(stringResource(name)) },
                    )
                }
        }
    }
}

/** Translated stretches' originals, as plain text a paragraph each, selectable so they can be copied. */
@Composable
fun ReaderOriginalDialog(markups: List<String>, onDismissRequest: () -> Unit) {
    val text = remember(markups) { markups.joinToString("\n\n") { Jsoup.parse(it).text() } }
    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.translation_original)) },
        text = { SelectionContainer(Modifier.verticalScroll(rememberScrollState())) { Text(text) } },
        confirmButton = { TextButton(onClick = onDismissRequest) { Text(stringResource(MR.strings.action_close)) } },
    )
}
