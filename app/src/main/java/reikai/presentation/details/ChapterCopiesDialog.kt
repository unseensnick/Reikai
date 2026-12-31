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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.icerock.moko.resources.StringResource
import reikai.domain.chapter.CopyMark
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
data class CopyLine(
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

/** The selection's copy actions, and the dialog the first of them opens over what was selected at the tap. Both read
 *  in the model, so neither closing the page nor turning the phone drops one. */
@Composable
internal fun rememberCopyMarkActions(
    behavior: EntryDetailsBehavior,
    onOpenCopy: (ownerId: Long, chapterId: Long) -> Unit,
    selected: Int,
): CopyMarkActions {
    val marking = behavior.duplicateMarking
    val lines by marking.openCopies.collectAsState()
    val coverage by marking.coveragePrompt.collectAsState()
    coverage?.let { prompt ->
        ChapterCoverageDialog(
            edit = prompt.edit,
            onDismissRequest = marking::closeCoverage,
            onSave = { edit, value ->
                marking.saveCoverage(edit, value)
                behavior.clearSelection()
            },
        )
    } ?: lines?.let { shown ->
        fun finish(write: DuplicateMarking.(List<MarkableChapter>) -> Unit) = { line: CopyLine ->
            marking.write(line.copies.map { it.chapter })
            behavior.clearSelection()
            marking.closeCopies()
        }
        ChapterCopiesDialog(
            lines = shown,
            onOpen = { onOpenCopy(it.chapter.ownerId, it.id) },
            onCoverage = marking::showCoverage,
            onKeepSeparate = finish(DuplicateMarking::keepSeparate),
            onMatchAutomatically = finish(DuplicateMarking::matchAutomatically),
            onDismissRequest = marking::closeCopies,
        )
    }
    return CopyMarkActions(
        showCopies = {
            val duplicates = behavior.state.value.copiesToAdd(true).keys
            marking.showCopies(selected, duplicates, behavior.copiesOfSelected(withDuplicates = true))
        },
        markSame = {
            val copies = behavior.copiesOfSelected(withDuplicates = false)
            marking.markSame { copies().map { it.chapter } }
            behavior.clearSelection()
        }.takeIf { selected > 1 },
    )
}

// no ViewModel: pure UI, no async state.
@Composable
internal fun ChapterCopiesDialog(
    lines: List<CopyLine>,
    onOpen: (ChapterCopy) -> Unit,
    onCoverage: (ChapterCopy) -> Unit,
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
                    CopyLineRow(line, onOpen, onCoverage, onKeepSeparate, onMatchAutomatically)
                }
            }
        },
    )
}

@Composable
private fun CopyLineRow(
    line: CopyLine,
    onOpen: (ChapterCopy) -> Unit,
    onCoverage: (ChapterCopy) -> Unit,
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
                TextButton(onClick = { onCoverage(single) }) {
                    Text(text = stringResource(MR.strings.action_chapter_coverage))
                }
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
