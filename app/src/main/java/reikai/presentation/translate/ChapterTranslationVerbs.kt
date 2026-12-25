package reikai.presentation.translate

import android.content.Context
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import logcat.LogPriority
import reikai.domain.library.StoredType
import reikai.domain.merge.MergeScope
import reikai.translate.Billing
import reikai.translate.Deletion
import reikai.translate.Payees
import reikai.translate.PickedChapter
import reikai.translate.TranslationActions
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * A details page's Translate, Translate again and Delete translation for the chapters a user picked, for manga and
 * novels alike: an engine that charges per use asks before queuing any, a delete always asks, and each ends in a
 * snackbar. The work runs on [appScope], so leaving the page cannot cut it short.
 */
class ChapterTranslationVerbs<C>(
    private val scope: CoroutineScope,
    private val appScope: CoroutineScope,
    private val snackbar: SnackbarHostState,
    private val context: Context,
    private val clearSelection: () -> Unit,
    /**
     * What would charge for the chapters, to be asked anew when again, null when nothing does; read off Main, since it
     * may check model files.
     */
    private val billing: suspend (chapters: List<C>, again: Boolean) -> Billing?,
    /** Above how many chapters a Translate asks first even where nothing charges; 0 never. */
    private val askAbove: () -> Int,
    /**
     * Queues the chapters, to be asked anew when again, agreeing to pay the engine named, null when none was asked
     * about; how many were added.
     */
    private val queue: suspend (chapters: List<C>, again: Boolean, agreed: Payees?) -> Int,
    /** Deletes the chapters' translations. */
    private val forget: suspend (chapters: List<C>) -> Deletion,
) {
    sealed interface Ask<C> {
        /** [billing] null where nothing charges and the ask is only for how many chapters there are. */
        data class Translate<C>(
            val chapters: List<C>,
            val again: Boolean,
            val billing: Billing?,
            val left: Int,
        ) : Ask<C>

        /** [billing] is what charges to translate them again, null where nothing does. */
        data class Delete<C>(val chapters: List<C>, val billing: Billing?) : Ask<C>
    }

    val asking: StateFlow<Ask<C>?>
        field = MutableStateFlow<Ask<C>?>(null)

    /**
     * Queues [chapters], to be asked anew when [again], their old answers kept until then; [left] more were picked but
     * cannot be queued (a manga chapter not downloaded, whose pages the queue reads from its download), which the
     * snackbar counts.
     */
    fun translate(chapters: List<C>, again: Boolean, left: Int = 0) {
        clearSelection()
        when {
            chapters.isEmpty() -> scope.launch {
                snackbar.showSnackbar(
                    if (left > 0) {
                        context.pluralStringResource(MR.plurals.translation_not_downloaded, left, left)
                    } else {
                        context.stringResource(MR.strings.translation_nothing_to_queue)
                    },
                )
            }
            else -> scope.launch {
                val paid = billing(chapters, again)
                if (paid != null || askAbove().let { it > 0 && chapters.size > it }) {
                    asking.value = Ask.Translate(chapters, again, paid, left)
                } else {
                    queueNow(chapters, again, agreed = null, left)
                }
            }
        }
    }

    /** Asks before deleting [chapters]' translations. */
    fun delete(chapters: List<C>) {
        if (chapters.isNotEmpty()) scope.launch { asking.value = Ask.Delete(chapters, billing(chapters, true)) }
    }

    fun confirm(ask: Ask<C>) {
        asking.value = null
        when (ask) {
            is Ask.Translate -> queueNow(ask.chapters, ask.again, ask.billing?.payees, ask.left)
            is Ask.Delete -> deleteNow(ask.chapters)
        }
    }

    fun dismiss() {
        asking.value = null
    }

    private fun queueNow(chapters: List<C>, again: Boolean, agreed: Payees?, left: Int) {
        scope.launch {
            val added = appScope.outliving { queue(chapters, again, agreed) }
            snackbar.showSnackbar(queuedMessage(context, added, left))
        }
    }

    private fun deleteNow(chapters: List<C>) {
        clearSelection()
        scope.launch {
            val deletion = appScope.outliving { forget(chapters) }
            deleteFailure(deletion)?.let { snackbar.showSnackbar(context.stringResource(it)) }
        }
    }

    companion object {
        /**
         * [type]'s verbs through [actions], each chapter [picked] for the queue; [members] are read as a verb runs, so
         * a merged series queued from any member shares its switch.
         */
        fun <C> of(
            actions: TranslationActions,
            type: StoredType,
            scope: CoroutineScope,
            appScope: CoroutineScope,
            snackbar: SnackbarHostState,
            context: Context,
            clearSelection: () -> Unit,
            members: () -> Collection<Long>,
            picked: (C) -> PickedChapter,
            mergeScope: () -> MergeScope,
        ) = ChapterTranslationVerbs<C>(
            scope,
            appScope,
            snackbar,
            context,
            clearSelection,
            billing = { chapters, again ->
                withIOContext {
                    if (again) actions.billing(type) else actions.billing(type, chapters.map(picked), mergeScope())
                }
            },
            askAbove = { actions.askAbove },
            queue = { chapters, again, agreed ->
                val chosen = chapters.map(picked)
                if (again) {
                    actions.translateAgain(type, chosen, members(), agreed, mergeScope())
                } else {
                    actions.translate(type, chosen, members(), agreed, mergeScope())
                }
            },
            forget = { chapters -> actions.delete(type, chapters.map(picked), mergeScope()) },
        )
    }
}

/** [verbs]' questions, drawn over the details page that owns them. */
@Composable
fun <C> ChapterTranslationDialogs(verbs: ChapterTranslationVerbs<C>) {
    val ask by verbs.asking.collectAsState()
    when (val shown = ask) {
        is ChapterTranslationVerbs.Ask.Translate -> TranslateAskDialog(
            count = shown.chapters.size,
            billing = shown.billing,
            again = shown.again,
            onConfirm = { verbs.confirm(shown) },
            onDismissRequest = verbs::dismiss,
        )
        is ChapterTranslationVerbs.Ask.Delete -> DeleteTranslationsDialog(
            count = shown.chapters.size,
            billing = shown.billing,
            onConfirm = { verbs.confirm(shown) },
            onDismissRequest = verbs::dismiss,
        )
        null -> Unit
    }
}

/**
 * What [work] came to, run on this scope, the app's, so a closed page does not cut it off; null where it threw (a full
 * phone), for its caller to say so, since thrown at the app scope it would crash a debug build and be told to nobody.
 */
suspend fun <T : Any> CoroutineScope.outliving(work: suspend () -> T): T? = async {
    runCatchingCancellable { work() }
        .onFailure { e -> logcat(LogPriority.ERROR, e) { "A translation verb failed" } }
        .getOrNull()
}.await()

/**
 * What a snackbar says of a delete that left something or, where null, threw, on a details page and in the library
 * alike; null for one that left nothing.
 */
fun deleteFailure(deletion: Deletion?): StringResource? = when (deletion) {
    Deletion.WHOLE -> null
    Deletion.PARTLY, null -> MR.strings.translation_delete_failed
    Deletion.NOT_SAVED -> MR.strings.translation_delete_not_saved
}

/**
 * What a snackbar says once a Translate queued [added] chapters, null where it failed, on a details page and in the
 * library alike, and how many picked were [left] out as not downloaded.
 */
fun queuedMessage(context: Context, added: Int?, left: Int = 0): String = listOfNotNull(
    when (added) {
        null -> context.stringResource(MR.strings.translation_start_failed)
        0 -> context.stringResource(MR.strings.translation_already_queued)
        else -> context.pluralStringResource(MR.plurals.translation_queued, added, added)
    },
    left.takeIf { it > 0 }?.let { context.pluralStringResource(MR.plurals.translation_not_downloaded, it, it) },
).joinToString(". ")
