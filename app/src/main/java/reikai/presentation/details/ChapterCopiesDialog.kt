package reikai.presentation.details

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.launch
import reikai.domain.chapter.CopyMark
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

/** One chapter row a source holds, as the copies dialog names it. [sourceName] is null outside a merged series. */
data class ChapterCopy(
    val id: Long,
    val chapter: MarkableChapter,
    val name: String,
    val sourceName: String?,
    val scanlator: String?,
)

/** A line of the copies dialog: one copy, or with several chapters selected all of one source's. */
internal data class CopyLine(
    val copies: List<ChapterCopy>,
    val marks: Set<CopyMark>,
    val canKeepSeparate: Boolean,
)

/**
 * The lines for [copies], the [selected] rows and their copies. Several rows give a line per source, so one tap
 * splits a whole run off. [duplicates] are the rows shown as copies of each other, which may be the ones selected.
 * Keep separate is left out where nothing is matched, or everything is separate already.
 */
internal fun copyLines(
    copies: List<ChapterCopy>,
    marks: Map<MarkableChapter, CopyMark?>,
    selected: Int,
    duplicates: Set<Long>,
): List<CopyLine> {
    val matched = copies.size > selected || copies.any { it.id in duplicates }
    return (if (selected == 1) copies.map(::listOf) else copies.groupBy { it.chapter.ownerId }.values).map { line ->
        val own = line.map { marks[it.chapter] }
        CopyLine(line, own.filterNotNull().toSet(), matched && own.any { it != CopyMark.KeepSeparate })
    }
}

internal val CopyMark.label: StringResource
    get() = when (this) {
        CopyMark.NeverSkip, CopyMark.KeepSeparate -> MR.strings.chapter_kept_separate
        is CopyMark.Group -> MR.strings.chapter_marked_copy
    }

internal fun EntryDetailsScreenState.copiesToAdd(withDuplicates: Boolean): Map<Long, List<Long>> =
    (this as? EntryDetailsScreenState.Loaded)?.chapters?.duplicates?.copies?.takeIf { withDuplicates }.orEmpty()

/** The selection's copy actions, and the dialog the first of them opens over what was selected at the tap. */
@Composable
internal fun rememberCopyMarkActions(
    behavior: EntryDetailsBehavior,
    onOpenCopy: (ownerId: Long, chapterId: Long) -> Unit,
    selected: Int,
): CopyMarkActions {
    val scope = rememberCoroutineScope()
    var lines by remember { mutableStateOf<List<CopyLine>?>(null) }
    lines?.let { shown ->
        fun finish(write: DuplicateMarking.(List<MarkableChapter>) -> Unit) = { line: CopyLine ->
            behavior.duplicateMarking.write(line.copies.map { it.chapter })
            behavior.clearSelection()
            lines = null
        }
        ChapterCopiesDialog(
            lines = shown,
            onOpen = { onOpenCopy(it.chapter.ownerId, it.id) },
            onKeepSeparate = finish(DuplicateMarking::keepSeparate),
            onMatchAutomatically = finish(DuplicateMarking::matchAutomatically),
            onDismissRequest = { lines = null },
        )
    }
    return CopyMarkActions(
        showCopies = {
            scope.launch {
                lines = withIOContext {
                    val copies = behavior.copiesOfSelected(withDuplicates = true)
                    val marks = behavior.duplicateMarking.marksOf(copies.map { it.chapter })
                    copyLines(copies, marks, selected, behavior.state.value.copiesToAdd(true).keys)
                }
            }
        },
        markSame = {
            scope.launch {
                val copies = withIOContext { behavior.copiesOfSelected(withDuplicates = false).map { it.chapter } }
                behavior.duplicateMarking.markSame(copies)
                behavior.clearSelection()
            }
            Unit
        }.takeIf { selected > 1 },
    )
}

// no ViewModel: pure UI, no async state.
@Composable
internal fun ChapterCopiesDialog(
    lines: List<CopyLine>,
    onOpen: (ChapterCopy) -> Unit,
    onKeepSeparate: (CopyLine) -> Unit,
    onMatchAutomatically: (CopyLine) -> Unit,
    onDismissRequest: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            TextButton(onClick = onDismissRequest) { Text(text = stringResource(MR.strings.action_close)) }
        },
        title = { Text(text = stringResource(MR.strings.chapter_copies)) },
        text = {
            LazyColumn {
                itemsIndexed(lines) { index, line ->
                    if (index > 0) HorizontalDivider()
                    CopyLineRow(line, onOpen, onKeepSeparate, onMatchAutomatically)
                }
            }
        },
    )
}

@Composable
private fun CopyLineRow(
    line: CopyLine,
    onOpen: (ChapterCopy) -> Unit,
    onKeepSeparate: (CopyLine) -> Unit,
    onMatchAutomatically: (CopyLine) -> Unit,
) {
    val single = line.copies.singleOrNull()
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        val count = pluralStringResource(MR.plurals.manga_num_chapters, line.copies.size, line.copies.size)
        Text(
            text = single?.name ?: line.copies.first().sourceName ?: count,
            style = MaterialTheme.typography.bodyLarge,
        )
        val details = if (single != null) {
            listOf(single.sourceName, single.scanlator)
        } else {
            listOf(count.takeIf { line.copies.first().sourceName != null })
        }
        val marks = line.marks.map { it.label }.distinct().map { stringResource(it) }
        (details.filterNot { it.isNullOrBlank() } + marks).takeIf { it.isNotEmpty() }?.let {
            Text(
                text = it.joinToString(" • "),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow {
            if (single != null) {
                TextButton(onClick = { onOpen(single) }) { Text(text = stringResource(MR.strings.action_open)) }
            }
            if (line.canKeepSeparate) {
                TextButton(onClick = { onKeepSeparate(line) }) {
                    Text(text = stringResource(MR.strings.action_keep_separate))
                }
            }
            if (line.marks.isNotEmpty()) {
                TextButton(onClick = { onMatchAutomatically(line) }) {
                    Text(text = stringResource(MR.strings.action_match_automatically))
                }
            }
        }
    }
}
