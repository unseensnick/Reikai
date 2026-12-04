package reikai.presentation.character

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.navigation3.runtime.NavKey
import dev.zacsweers.metrox.viewmodel.assistedMetroViewModel
import kotlinx.serialization.Serializable
import mihon.core.navigation.LocalNavigator
import reikai.domain.entry.EntryId

/** An entry's character sheet as a page, opened from its details page for the member it shows. */
@Serializable
data class CharacterSheetRoute(val entry: EntryId) : NavKey

@Composable
fun CharacterSheetScreen(entry: EntryId) {
    val navigator = LocalNavigator.current
    val model = assistedMetroViewModel<CharacterSheetModel, CharacterSheetModel.Factory> { create(entry) }
    Surface(Modifier.fillMaxSize()) {
        CharacterSheetContent(model, onClose = navigator::pop)
    }
}
