package reikai.presentation.chapter

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AppBar
import kotlinx.serialization.Serializable
import mihon.core.navigation.LocalNavigator
import reikai.domain.entry.EntryId
import reikai.domain.reader.ChapterProgress
import reikai.presentation.components.ContentTypeBadge
import reikai.presentation.components.progressWhileUnread
import reikai.presentation.components.readProgressLabel
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.FastScrollLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen

@Serializable
data class UnavailableChaptersRoute(val entry: EntryId? = null) : NavKey

@Composable
fun UnavailableChaptersScreen(entry: EntryId?) {
    val navigator = LocalNavigator.current
    val viewModel = assistedMetroViewModel<UnavailableChaptersViewModel, UnavailableChaptersViewModel.Factory> {
        create(entry)
    }
    val rows by viewModel.state.collectAsState()
    UnavailableChaptersContent(rows, showType = entry == null, navigateUp = navigator::pop)
}

@Composable
internal fun UnavailableChaptersContent(rows: List<UnavailableRow>?, showType: Boolean, navigateUp: () -> Unit) {
    Scaffold(
        topBar = {
            AppBar(
                title = stringResource(MR.strings.unavailable_chapters),
                navigateUp = navigateUp,
                scrollBehavior = it,
            )
        },
    ) { padding ->
        when {
            rows == null -> LoadingScreen(Modifier.padding(padding))
            rows.isEmpty() -> EmptyScreen(MR.strings.unavailable_chapters_empty, Modifier.padding(padding))
            else -> FastScrollLazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                item(contentType = "explanation") {
                    Text(
                        text = stringResource(MR.strings.unavailable_chapters_explanation),
                        modifier = Modifier.padding(MaterialTheme.padding.medium),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                items(
                    items = rows,
                    key = { "${it.entry.contentType}-${it.chapter.id}" },
                    contentType = { "chapter" },
                ) { row ->
                    UnavailableChapterItem(row, showType)
                }
            }
        }
    }
}

@Composable
private fun UnavailableChapterItem(row: UnavailableRow, showType: Boolean) {
    val chapter = row.chapter
    val position = when (row.entry) {
        is EntryId.Manga -> ChapterProgress.Pages(chapter.progress.toInt(), chapter.pageCount)
        is EntryId.Novel -> ChapterProgress.Percent.clamped(chapter.progress)
    }
    val status = readProgressLabel(progressWhileUnread(position, chapter.read)) ?: stringResource(
        when {
            chapter.read -> MR.strings.label_read_chapters
            position.hasStarted -> MR.strings.label_started
            else -> MR.strings.unread
        },
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = MaterialTheme.padding.medium, vertical = MaterialTheme.padding.small),
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showType) ContentTypeBadge(row.entry.contentType)
            Text(chapter.title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        }
        Text(chapter.name, style = MaterialTheme.typography.titleSmall)
        Text(
            text = listOfNotNull(
                row.sourceName,
                status,
                if (chapter.bookmark) stringResource(MR.strings.action_filter_bookmarked) else null,
            ).joinToString(" • "),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
