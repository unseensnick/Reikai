package reikai.presentation.character

import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import eu.kanade.presentation.components.AdaptiveSheet
import reikai.domain.entry.EntryId

/**
 * The reader's way in: the sheet over the page, since the reader has no route to push. The model is keyed by
 * [entry], because the reader's models live as long as its Activity and a merged series opens several sheets.
 */
@Composable
fun ReaderCharacterSheet(entry: EntryId, onDismissRequest: () -> Unit) {
    val model = assistedMetroViewModel<CharacterSheetModel, CharacterSheetModel.Factory>(key = "characters $entry") {
        create(entry)
    }
    AdaptiveSheet(onDismissRequest = onDismissRequest) {
        CharacterSheetContent(model, onClose = onDismissRequest, modifier = Modifier.heightIn(max = 600.dp))
    }
}
