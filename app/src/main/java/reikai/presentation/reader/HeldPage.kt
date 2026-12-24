package reikai.presentation.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage

/**
 * The page a manga chapter's place is held at, with the ones turned past before it that a failure falls back
 * to: a page can still be loading when it is turned to, and one that then fails is never saved as the place.
 */
class HeldPage private constructor(val page: ReaderPage, private val before: List<ReaderPage>) {

    /** The newest page that has not failed, or null when every one did. */
    fun place(): ReaderPage? = (before + page).lastOrNull { it.status !is Page.State.Error }

    companion object {
        /** [page] turned to while [held] waits; nothing older than a loaded page can be fallen back to. */
        fun turnedTo(page: ReaderPage, held: HeldPage?): HeldPage {
            val turned = held?.let { it.before + it.page }.orEmpty()
            val loaded = turned.indexOfLast { it.status == Page.State.Ready }
            return HeldPage(page, turned.drop(loaded.coerceAtLeast(0)))
        }
    }
}
