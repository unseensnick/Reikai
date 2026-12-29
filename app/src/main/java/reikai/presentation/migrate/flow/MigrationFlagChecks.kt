package reikai.presentation.migrate.flow

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.Saver
import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.flow.Flow
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.LabeledCheckbox
import tachiyomi.presentation.core.i18n.stringResource

/** The data-to-migrate checkboxes, rendered wherever a migration is confirmed. Only [applicable]
 *  flags are offered: a flag no entry in this migration can use is left out, never shown disabled. */
@Composable
internal fun MigrationFlagChecks(
    preview: Flow<Result<MigrationChapterPreview?>>,
    applicable: Set<MigrationDataFlag>,
    selected: Set<MigrationDataFlag>,
    onToggle: (MigrationDataFlag) -> Unit,
) {
    // Iterated in enum order so the list does not reshuffle between openings.
    MigrationDataFlag.entries.filter { it in applicable }.forEach { flag ->
        LabeledCheckbox(
            label = stringResource(flag.label()),
            checked = flag in selected,
            onCheckedChange = { onToggle(flag) },
        )
        if (flag == MigrationDataFlag.REMOVE_DOWNLOAD && flag in selected) {
            Text(stringResource(MR.strings.recovery_downloads_kept), style = MaterialTheme.typography.bodySmall)
        }
        if (flag == MigrationDataFlag.CHAPTER && flag in selected) {
            val result by key(preview) { preview.collectAsState(initial = null) }
            val counts = result?.getOrNull()
            val summary = when {
                result == null -> return@forEach
                counts == null -> stringResource(MR.strings.migrationFlow_previewUnavailable)
                counts.incomplete -> stringResource(
                    MR.strings.migrationFlow_partialPreview,
                    counts.matched,
                    counts.unresolved,
                )
                else -> stringResource(MR.strings.migrationFlow_chapterPreview, counts.matched, counts.unresolved)
            }
            Text(
                summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun MigrationDataFlag.label(): StringResource = when (this) {
    MigrationDataFlag.CHAPTER -> MR.strings.chapters
    MigrationDataFlag.CATEGORY -> MR.strings.categories
    MigrationDataFlag.CUSTOM_COVER -> MR.strings.custom_cover
    MigrationDataFlag.NOTES -> MR.strings.migration_notes_characters
    MigrationDataFlag.REMOVE_DOWNLOAD -> MR.strings.delete_downloaded
    MigrationDataFlag.CUSTOM_INFO -> MR.strings.custom_entry_info
}

/** Flag sets survive rotation as their names; the enum itself is not parcelable. */
internal val migrationFlagSaver: Saver<Set<MigrationDataFlag>, List<String>> = Saver(
    save = { flags -> flags.map { it.name } },
    restore = { names -> names.mapTo(LinkedHashSet()) { MigrationDataFlag.valueOf(it) } },
)
