package reikai.presentation.backup

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoMap
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.binding
import dev.zacsweers.metrox.viewmodel.ViewModelKey
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreWorker
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.Serializable
import mihon.core.navigation.LocalNavigator
import reikai.data.backup.RestoreReport
import reikai.data.backup.RestoreReportStore
import reikai.data.backup.RestoreReviewCandidate
import reikai.data.backup.RestoreReviewReader
import reikai.data.backup.RestoreSection
import reikai.data.backup.RestoreSectionOutcome
import reikai.domain.entry.EntryId
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.presentation.details.detailsRoute
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.SectionCard
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import java.text.DateFormat
import java.util.Date
import kotlin.time.Instant

@Serializable
data object RestoreReportRoute : NavKey

@Composable
fun RestoreReportScreen() {
    val navigator = LocalNavigator.current
    val viewModel = metroViewModel<RestoreReportViewModel>()
    val state by viewModel.state.collectAsState()

    Scaffold(
        topBar = {
            AppBar(
                title = stringResource(MR.strings.restore_report_title),
                navigateUp = navigator::pop,
                scrollBehavior = it,
            )
        },
    ) { contentPadding ->
        LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = contentPadding) {
            item {
                SectionCard {
                    Column(
                        modifier = Modifier.padding(MaterialTheme.padding.medium),
                        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
                    ) {
                        Text(state.headline, style = MaterialTheme.typography.titleMedium)
                        state.times.forEach { Text(it) }
                        if (state.shown.isActive) {
                            TextButton(onClick = viewModel::cancel) { Text(stringResource(MR.strings.action_cancel)) }
                        } else if (state.shown != RestoreReportShown.NONE) {
                            TextButton(onClick = viewModel::share) { Text(stringResource(MR.strings.action_share)) }
                        }
                    }
                }
            }
            if (state.sections.isNotEmpty()) {
                item {
                    SectionCard {
                        Column(Modifier.padding(MaterialTheme.padding.medium)) {
                            state.sections.forEach { Text(it) }
                        }
                    }
                }
            }
            if (state.problems.isNotEmpty()) {
                item {
                    Text(
                        stringResource(MR.strings.restore_report_problems),
                        modifier = Modifier.padding(MaterialTheme.padding.medium),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                itemsIndexed(state.problems, key = { index, _ -> index }) { _, problem ->
                    Text(
                        problem,
                        modifier = Modifier.padding(
                            horizontal = MaterialTheme.padding.medium,
                            vertical = MaterialTheme.padding.extraSmall,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
            reviewItems(state, viewModel::review) { navigator.push(it.detailsRoute()) }
        }
    }
}

private fun LazyListScope.reviewItems(
    state: RestoreReportViewModel.State,
    onReview: () -> Unit,
    onOpen: (EntryId) -> Unit,
) {
    val review = state.review
    if (review == null) {
        if (state.canReview) {
            item {
                TextButton(onClick = onReview, modifier = Modifier.padding(horizontal = MaterialTheme.padding.small)) {
                    Text(stringResource(MR.strings.restore_report_review))
                }
            }
        }
        return
    }
    item {
        Text(
            stringResource(
                when {
                    review is RestoreReportViewModel.Review.Unavailable -> MR.strings.restore_report_review_unavailable
                    (review as RestoreReportViewModel.Review.Found).candidates.isEmpty() ->
                        MR.strings.restore_report_review_empty
                    else -> MR.strings.restore_report_review_hint
                },
            ),
            modifier = Modifier.padding(MaterialTheme.padding.medium),
        )
    }
    if (review !is RestoreReportViewModel.Review.Found) return
    items(review.candidates, key = { "${it.restored.contentType}:${it.restored.rawId}" }) { match ->
        SectionCard {
            Column(Modifier.padding(MaterialTheme.padding.medium)) {
                Text(match.title, style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = { onOpen(match.restored) }) {
                    Text(stringResource(MR.strings.restore_report_open_restored))
                }
                TextButton(onClick = { onOpen(match.existing) }) {
                    Text(stringResource(MR.strings.restore_report_open_existing))
                }
            }
        }
    }
}

/** What the screen calls the last restore, which the saved status alone cannot say. */
enum class RestoreReportShown(val isActive: Boolean = false) {
    NONE,
    WAITING(isActive = true),
    RUNNING(isActive = true),
    FINISHED,
    CANCELLED,
    FAILED,
    INTERRUPTED,
}

/**
 * A queued restore whose run has not begun yet still has the previous report saved, and a report left RUNNING with
 * nothing queued is one the process lost.
 */
internal fun restoreReportShown(report: RestoreReport?, restorePending: Boolean): RestoreReportShown = when {
    restorePending && report?.status != RestoreReport.Status.RUNNING -> RestoreReportShown.WAITING
    report == null -> RestoreReportShown.NONE
    else -> when (report.status) {
        RestoreReport.Status.RUNNING ->
            if (restorePending) RestoreReportShown.RUNNING else RestoreReportShown.INTERRUPTED
        RestoreReport.Status.FINISHED -> RestoreReportShown.FINISHED
        RestoreReport.Status.CANCELLED -> RestoreReportShown.CANCELLED
        RestoreReport.Status.FAILED -> RestoreReportShown.FAILED
    }
}

@Inject
@ViewModelKey
@ContributesIntoMap(AppScope::class, binding = binding<ViewModel>())
class RestoreReportViewModel(
    private val context: Context,
    private val store: RestoreReportStore,
    private val reviewReader: RestoreReviewReader,
    private val libraryPreferences: ReikaiLibraryPreferences,
) : ViewModel() {

    val state: StateFlow<State>
        field = MutableStateFlow(State())

    private val review = MutableStateFlow<Review?>(null)

    init {
        viewModelScope.launchIO {
            store.load()
            val merging = libraryPreferences.seriesMergingEnabled.get()
            val pending = BackupRestoreWorker.isPendingFlow(context.workManager)
            combine(store.report, pending, review) { report, restorePending, review ->
                val shown = restoreReportShown(report, restorePending)
                val added = report?.addedIds().orEmpty()
                state(report, shown).copy(
                    // Only once the run has ended, since a running one is still adding series.
                    canReview = merging && !shown.isActive && added.values.any { !it.isEmpty() },
                    review = review,
                )
            }.collect { state.value = it }
        }
    }

    fun cancel() = BackupRestoreWorker.stop(context.workManager)

    fun review() {
        val report = store.report.value ?: return
        val endedAt = report.finishedAt?.let { Instant.fromEpochMilliseconds(it) }
        viewModelScope.launchIO {
            review.value = reviewReader.review(report.addedIds(), endedAt)
                ?.let { Review.Found(it) }
                ?: Review.Unavailable
        }
    }

    private fun RestoreReport.addedIds(): Map<StoredType, LongRange> = sections.mapNotNull { outcome ->
        when (outcome.section) {
            RestoreSection.MANGA -> StoredType.MANGA to outcome.addedIds
            RestoreSection.NOVELS -> StoredType.NOVELS to outcome.addedIds
            else -> null
        }
    }.toMap()

    sealed interface Review {
        /** The library is too large to compare whole. */
        data object Unavailable : Review

        data class Found(val candidates: List<RestoreReviewCandidate>) : Review
    }

    fun share() {
        val current = state.value
        val text = (listOf(current.headline) + current.times + current.sections + current.problems).joinToString("\n")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        context.startActivity(
            Intent.createChooser(intent, context.stringResource(MR.strings.action_share))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    // The screen's lines are built here, once, so the shared text is exactly what the screen shows.
    private fun state(report: RestoreReport?, shown: RestoreReportShown): State {
        val waiting = shown == RestoreReportShown.WAITING
        val headline = when (shown) {
            RestoreReportShown.NONE -> ""
            RestoreReportShown.WAITING -> context.stringResource(MR.strings.restore_report_waiting)
            RestoreReportShown.RUNNING -> context.stringResource(MR.strings.restore_report_running)
            RestoreReportShown.FINISHED -> context.stringResource(MR.strings.restore_report_finished)
            RestoreReportShown.CANCELLED -> context.stringResource(MR.strings.restore_report_cancelled)
            RestoreReportShown.FAILED ->
                context.stringResource(MR.strings.restore_report_failed, report?.error.orEmpty())
            RestoreReportShown.INTERRUPTED -> context.stringResource(MR.strings.restore_report_interrupted)
        }
        // While waiting, the saved report is the previous run's, so none of it is shown.
        if (report == null || waiting) return State(shown = shown, headline = headline)
        val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        return State(
            shown = shown,
            headline = headline,
            times = listOfNotNull(
                context.stringResource(MR.strings.restore_report_started, format.format(Date(report.startedAt))),
                report.finishedAt?.let {
                    context.stringResource(MR.strings.restore_report_ended, format.format(Date(it)))
                },
            ),
            sections = buildList {
                report.sections.forEach { add(sectionLine(it, shown == RestoreReportShown.RUNNING)) }
                if (report.chapterConflicts > 0) {
                    add(context.stringResource(MR.strings.restore_report_chapter_conflicts, report.chapterConflicts))
                }
            },
            problems = report.failures.map {
                context.stringResource(MR.strings.restore_report_section, label(it.section), it.message)
            } + listOfNotNull(
                (report.failureCount - report.failures.size).takeIf { it > 0 }
                    ?.let { context.stringResource(MR.strings.restore_report_unlisted, it) },
            ),
        )
    }

    private fun sectionLine(outcome: RestoreSectionOutcome, running: Boolean): String {
        val isLibrary = outcome.section == RestoreSection.MANGA || outcome.section == RestoreSection.NOVELS
        val parts = buildList {
            if (isLibrary) add(context.stringResource(MR.strings.restore_report_section_restored, outcome.restored))
            if (outcome.failed >
                0
            ) {
                add(context.stringResource(MR.strings.restore_report_section_failed, outcome.failed))
            }
            when {
                !outcome.done && running -> add(context.stringResource(MR.strings.restore_report_section_running))
                !outcome.done -> add(context.stringResource(MR.strings.restore_report_section_not_reached))
                !isLibrary && outcome.failed == 0 -> add(context.stringResource(MR.strings.restore_report_section_done))
            }
        }
        return context.stringResource(MR.strings.restore_report_section, label(outcome.section), parts.joinToString())
    }

    private fun label(section: RestoreSection) = context.stringResource(
        when (section) {
            RestoreSection.CATEGORIES -> MR.strings.categories
            RestoreSection.MANGA -> MR.strings.content_type_manga
            RestoreSection.NOVELS -> MR.strings.content_type_novels
            RestoreSection.APP_SETTINGS -> MR.strings.app_settings
            RestoreSection.SOURCE_SETTINGS -> MR.strings.source_settings
            RestoreSection.SAVED_SEARCHES -> MR.strings.backup_feed_and_saved_searches
            RestoreSection.READER_FONTS -> MR.strings.restore_report_reader_fonts
            RestoreSection.EXTENSION_REPOS -> MR.strings.extensionStores
            RestoreSection.EXTENSIONS -> MR.strings.label_extensions
        },
    )

    data class State(
        val shown: RestoreReportShown = RestoreReportShown.NONE,
        val headline: String = "",
        val times: List<String> = emptyList(),
        val sections: List<String> = emptyList(),
        val problems: List<String> = emptyList(),
        val canReview: Boolean = false,
        val review: Review? = null,
    )
}
