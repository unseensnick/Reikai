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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import reikai.presentation.translate.TranslateAheadDialog
import reikai.translate.Billing
import reikai.translate.Payees
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

/**
 * The line's Translate on the open chapter, its series switched on with it where told so: one that pays nothing is done
 * at once, and an engine that charges is asked about first, with how many chapters after it the tap counts for
 * ([TranslateAheadDialog]). Called outside the menu, which can hide, and take what it draws with it, as the ask is open.
 */
@Composable
fun rememberTranslateAsk(translation: ReaderTranslation): (switchedOn: Boolean) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var asking by rememberSaveable(stateSaver = askSaver) { mutableStateOf(null) }
    asking?.let { ask ->
        TranslateAheadDialog(
            billing = ask.billing,
            onConfirm = { more ->
                asking = null
                translation.translate(ask, more) { context.toast(MR.strings.translation_ask_number_not_saved) }
            },
            onDismissRequest = { asking = null },
        )
    }
    return { switchedOn ->
        scope.launch {
            val ask = translation.ask(switchedOn)
            when {
                ask != null -> asking = ask
                switchedOn -> translation.setOwn(true)
                else -> translation.retry()
            }
        }
    }
}

private val askSaver = listSaver<TranslateAsk?, Any>(
    save = { ask ->
        ask?.run { listOf(chapterId, billing.engine, billing.payees.joined, billing.rereads, switchedOn) }.orEmpty()
    },
    restore = { (chapterId, engine, payees, rereads, switchedOn) ->
        val billing = Billing(engine as String, Payees(payees as String), rereads as Boolean)
        TranslateAsk(chapterId as Long, billing, switchedOn as Boolean)
    },
)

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
