package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.model.ViewerChapters
import kotlinx.coroutines.flow.first
import tachiyomi.domain.manga.model.Manga

internal suspend fun ReaderViewModel.bindMangaViewer(
    selectRenderer: suspend () -> Unit,
    install: () -> Unit,
    deliver: (ViewerChapters) -> Unit,
) {
    // Discovery can suspend through a mode change. Start collecting the current pair only after it returns.
    val _ = state.first { it.manga != null }
    selectRenderer()
    var installed: Manga? = null
    viewerChanges.collect { state ->
        val manga = state.manga ?: return@collect
        if (installed != manga) {
            install()
            installed = manga
        }
        // A replacement needs the same chapters again, even if an earlier viewer already received them.
        state.viewerChapters?.let(deliver)
    }
}
