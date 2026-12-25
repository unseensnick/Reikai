package reikai.presentation.translate

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import mihon.core.navigation.LocalNavigator
import reikai.domain.library.ContentType
import reikai.domain.library.includes
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.components.LocalShownContent
import reikai.presentation.components.showUndo
import reikai.translate.QueueState
import reikai.translate.TranslationQueue
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

/**
 * The background translation queue as the downloads screen shows it: how many chapters wait and how many failed,
 * whether it runs, and whether translation is switched on, the queue hidden while it is off.
 */
data class TranslationQueueView(
    val left: Int,
    val paused: Boolean,
    val isOn: Boolean,
    val failed: Int = 0,
    /** Of [left], those held until something changes, which the queue screen says what. */
    val held: Int = 0,
    /** The queue could not be saved, so a restart would lose its latest changes until a save lands. */
    val notSaved: Boolean = false,
    /** An engine that charges ran past its length limit, which paused the queue. */
    val ranAway: Boolean = false,
)

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class TranslationQueueModel(
    private val queue: TranslationQueue,
    preferences: TranslationPreferences,
    @AppCoroutineScope private val appScope: CoroutineScope,
) : ViewModel() {

    val view: StateFlow<TranslationQueueView> =
        combine(queue.queued, queue.failed, queue.paused, preferences.enabled().changes(), queue.notSaved) {
                queued,
                failed,
                paused,
                isOn,
                notSaved,
            ->
            TranslationQueueView(
                queued.size,
                paused,
                isOn,
                failed.size,
                queued.count { it.state is QueueState.Held },
                notSaved,
            )
        }.combine(queue.stoppedRunaway) { view, ranAway -> view.copy(ranAway = ranAway) }.stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(STOP_MILLIS),
            TranslationQueueView(0, paused = false, isOn = false),
        )

    init {
        // The queue reads its file only when first touched, so one saved paused before a restart shows here too
        viewModelScope.launch { queue.restore() }
    }

    fun pause() = queue.pause()

    fun resume() {
        appScope.launch { queue.resume() }
    }

    fun retry() {
        appScope.launch { queue.retry() }
    }

    fun clear() {
        appScope.launch { queue.clear() }
    }

    fun undoClear() {
        appScope.launch { queue.undoClear() }
    }

    private companion object {
        const val STOP_MILLIS = 5_000L
    }
}

/**
 * Chapters waiting to be translated after their download, with Pause or Resume and Clear, opening the queue on a tap;
 * drawn while the queue holds something, failed chapters alone included, which offer Retry, or is paused. Clear offers its Undo on
 * [snackbarHostState].
 */
@Composable
fun TranslationQueueSection(snackbarHostState: SnackbarHostState, modifier: Modifier = Modifier) {
    val model = metroViewModel<TranslationQueueModel>()
    val view by model.view.collectAsStateWithLifecycle()
    // Above the return, since Clear empties the queue and the Undo it offers must outlive the row
    val offerUndo = rememberQueueClearedUndo(snackbarHostState, model::undoClear)
    val isEmpty = view.left == 0 && view.failed == 0
    // Paused, an empty one shows too, or what is queued next would wait with nothing here to resume it by
    if ((isEmpty && !view.paused) || !view.isOn) return
    val navigator = LocalNavigator.current
    Row(
        modifier.fillMaxWidth()
            .clickable { navigator.push(TranslationQueueRoute) }
            .padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(MR.strings.translation_queue_running), style = MaterialTheme.typography.titleSmall)
            Text(
                when {
                    view.left > 0 -> pluralStringResource(MR.plurals.translation_queue_left, view.left, view.left)
                    isEmpty -> stringResource(MR.strings.paused)
                    else -> pluralStringResource(MR.plurals.translation_queue_failed, view.failed, view.failed)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (view.held > 0) {
                Text(
                    pluralStringResource(MR.plurals.translation_queue_on_hold, view.held, view.held),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (view.ranAway) RunawayText()
            if (view.notSaved) {
                Text(
                    stringResource(MR.strings.translation_queue_not_saved),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        // Resume before Retry, which starts nothing while paused
        if (view.paused) {
            TextButton(onClick = model::resume) { Text(stringResource(MR.strings.action_resume)) }
        } else if (view.left == 0) {
            TextButton(onClick = model::retry) { Text(stringResource(MR.strings.action_retry)) }
        } else {
            TextButton(onClick = model::pause) { Text(stringResource(MR.strings.action_pause)) }
        }
        if (!isEmpty) {
            TextButton(
                onClick = {
                    model.clear()
                    offerUndo()
                },
            ) { Text(stringResource(MR.strings.action_clear)) }
        }
    }
}

/** Why the queue paused by itself: going on, each later chapter would pay for answers cut off too. */
@Composable
internal fun RunawayText(modifier: Modifier = Modifier) = Text(
    stringResource(MR.strings.translation_queue_ran_away),
    modifier,
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.error,
)

/** What a screen calls once it cleared the queue: the snackbar whose Undo runs [onUndo]. */
@Composable
internal fun rememberQueueClearedUndo(snackbarHostState: SnackbarHostState, onUndo: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return {
        scope.launch {
            val message = context.stringResource(MR.strings.translation_queue_cleared)
            if (snackbarHostState.showUndo(context, message)) onUndo()
        }
    }
}
