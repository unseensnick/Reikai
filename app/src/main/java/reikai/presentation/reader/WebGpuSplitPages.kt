package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * Remember a split for as long as its original page lives, even after the decoded image is evicted.
 * Values must be weak too: each InsertPage points back to its parent. Access under the viewer cache lock.
 */
internal class WebGpuSplitPages {
    private val halves = WeakHashMap<ReaderPage, WeakReference<InsertPage>>()

    operator fun get(page: ReaderPage): InsertPage? = halves[page]?.let { it.get() ?: createHalf(page) }

    fun split(page: ReaderPage): InsertPage = this[page] ?: createHalf(page)

    private fun createHalf(page: ReaderPage): InsertPage = InsertPage(page).also { halves[page] = WeakReference(it) }

    fun clear() = halves.clear()
}
