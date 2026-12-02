package reikai.presentation.reader

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import reikai.domain.novel.NovelReadingOrder

/**
 * One reader's view of read aloud: the session while it reads this reader's series ([novelId] in
 * [sourceScoped]), else nothing playing. Every verb of the reader's goes through here, so a reader of
 * another series cannot pause, step or mark someone else's speech, and a play there starts this
 * series instead. [memberIds], [order], [titles] and [chapterId] are the series' novels, its reading order,
 * the chapter titles the reader holds and the chapter it is on, which a session it starts begins with.
 */
class ReadAloudLink(
    private val session: ReadAloudSession,
    val novelId: Long,
    val sourceScoped: Boolean,
    private val memberIds: () -> List<Long>,
    private val order: () -> NovelReadingOrder?,
    private val titles: () -> Map<Long, String>,
    private val chapterId: () -> Long,
) {

    private var surface: ReadAloudSurface? = null

    /** Speech as this reader sees it. */
    val state: Flow<ReadAloudSessionState> = session.state
        .map { if (it.isOf(novelId, sourceScoped)) it else ReadAloudSessionState() }
        .distinctUntilChanged()

    fun owns(): Boolean = session.state.value.isOf(novelId, sourceScoped)

    fun play() {
        if (!owns()) start()
        val _ = session.play()
    }

    fun readFromHere() {
        if (!owns()) start()
        val _ = session.readFromHere()
    }

    fun pause() {
        if (owns()) session.pause()
    }

    fun stop() {
        if (owns()) session.stop()
    }

    fun nextParagraph() {
        val _ = if (owns()) session.nextParagraph() else play()
    }

    fun previousParagraph() {
        val _ = if (owns()) session.previousParagraph() else play()
    }

    /** The reader opened a chapter itself, which read aloud does not follow: one series, one place. */
    fun onUserNavigated() = stop()

    fun attach(surface: ReadAloudSurface) {
        this.surface = surface
        if (owns()) session.attach(surface, novelId to sourceScoped)
    }

    fun detach(surface: ReadAloudSurface) {
        if (this.surface === surface) this.surface = null
        val _ = session.detach(surface)
    }

    fun onRendererLanded() {
        if (owns()) {
            val _ = session.onRendererLanded()
        }
    }

    fun onWindowChanged() {
        if (owns()) {
            val _ = session.onWindowChanged()
        }
    }

    private fun start() =
        session.start(ReadAloudSeries(novelId, memberIds(), sourceScoped), order(), titles(), surface, chapterId())
}
