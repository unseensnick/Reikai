package reikai.translate

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import reikai.domain.library.StoredType
import reikai.util.writeTextWhole
import tachiyomi.core.common.util.system.logcat
import java.io.File

/**
 * A tap that counts for chapters of a series still to come: the engines it agreed to pay ([payees]), and how many more
 * chapters it pays for ([left]). [series] holds each member of a merged series by its source and address, so a row id
 * given to another series agrees to nothing.
 */
@Serializable
data class SeriesTap(
    val type: StoredType,
    val series: Set<String>,
    val payees: String,
    val left: Int,
    /** The chapters it paid for, by their own address: none is counted a second time. */
    val counted: Set<String> = emptySet(),
    /** Those of [counted] not at an end yet, by row id, which go on under it after a restart. */
    val going: Map<Long, String> = emptyMap(),
)

private val TranslatedChapter.address get() = "${owner.address}\u0000$chapterUrl"

/** Where the [SeriesTap]s are kept. */
interface SeriesTapStore {
    /** What is saved, none where it cannot be read as this build wrote it: money is spent on nothing less. */
    fun load(): List<SeriesTap>

    /** Saves [taps] in place of all before, false where that failed. */
    @IgnorableReturnValue
    fun save(taps: List<SeriesTap>): Boolean

    /** Kept while the app runs alone. */
    object Unsaved : SeriesTapStore {
        override fun load() = emptyList<SeriesTap>()
        override fun save(taps: List<SeriesTap>) = true
    }
}

/**
 * The [SeriesTap]s in a file the app's own backup never holds and Android's never copies, so none comes back on another
 * phone or from an earlier day.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class SeriesTapFile(context: Context) : SeriesTapStore {
    private val file by lazy { File(context.noBackupFilesDir, "translation_series_taps.json") }

    @Serializable
    private data class Saved(val form: Int, val taps: List<SeriesTap>)

    // One it cannot read is deleted, so a later build that can read it finds nothing old to spend on
    override fun load(): List<SeriesTap> {
        val saved = try {
            if (!file.exists()) return emptyList()
            Json.decodeFromString(Saved.serializer(), file.readText())
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "The taps for chapters to come could not be read, so they are over" }
            null
        }
        if (saved?.form == FORM) return saved.taps
        val _ = file.delete()
        return emptyList()
    }

    override fun save(taps: List<SeriesTap>): Boolean = try {
        if (taps.isEmpty()) {
            file.delete() || !file.exists()
        } else {
            file.writeTextWhole(Json.encodeToString(Saved.serializer(), Saved(FORM, taps)))
            true
        }
    } catch (e: Exception) {
        logcat(LogPriority.WARN, e) { "The taps for chapters to come could not be saved" }
        false
    }

    private companion object {
        const val FORM = 1
    }
}

/**
 * The [SeriesTap]s, one a series: each chapter a reader reaches that waits for Translate is given a tap of its own by it
 * ([take]), counted and saved before the chapter may pay, until none is left or something ends it: another engine,
 * account or model, one that runs away or refuses its key, an answer nothing could keep, a file that would not save. A
 * change writes the file, so none is made on the main thread.
 */
class SeriesTaps(private val store: SeriesTapStore) {

    // One tap's, with what its chapters' engines cut off in a row, by which it is told apart as it is counted down
    private class Held(val tap: SeriesTap, val cutOffs: CutOffs) {
        fun with(tap: SeriesTap) = Held(tap, cutOffs)
        fun isFor(type: StoredType, series: String) = tap.type == type && series in tap.series
    }

    // Null until read
    private val held = MutableStateFlow<List<Held>?>(null)

    /** Reads what is saved, once. */
    @Synchronized
    fun restore() {
        if (held.value == null) held.value = store.load().map(::newlyHeld)
    }

    private fun all(): List<Held> {
        restore()
        return held.value.orEmpty()
    }

    private fun newlyHeld(tap: SeriesTap): Held {
        lateinit var own: CutOffs
        own = CutOffs { end(own) }
        return Held(tap, own)
    }

    // What cannot be saved ends every tap, as a restart would otherwise spend on what an older file says
    @IgnorableReturnValue
    private fun save(next: List<Held>): Boolean {
        val saved = store.save(next.map { it.tap })
        if (!saved) store.save(emptyList())
        held.value = if (saved) next else emptyList()
        return saved
    }

    /** How many more chapters of [series] one counts for, zero where none does. */
    fun left(type: StoredType, series: String): Flow<Int> = held
        .map { all -> all.orEmpty().firstOrNull { it.isFor(type, series) }?.tap?.left ?: 0 }
        .distinctUntilChanged()

    /**
     * One tap for [chapter] and [more] after it, in place of any before on [series], agreeing to pay [payees]; returns
     * the chapter's own, null where it could not be saved.
     */
    @Synchronized
    fun agree(chapter: TranslatedChapter, series: Set<String>, payees: Payees, more: Int): Tap? {
        val type = chapter.key.type
        val others = all().filterNot { it.tap.type == type && it.tap.series.any(series::contains) }
        val own = newlyHeld(SeriesTap(type, series, payees.joined, more).counting(chapter))
        return if (save(others + own)) own.tapOn(chapter.chapterId, onChapter = true) else null
    }

    private fun SeriesTap.counting(chapter: TranslatedChapter) =
        copy(counted = counted + chapter.address, going = going + (chapter.chapterId to chapter.address))

    /** Whether one may have a tap for the chapter of row [chapterId], whatever series it is of. */
    fun mayTake(type: StoredType, chapterId: Long) =
        held.value.orEmpty().any { it.tap.type == type && (it.tap.left > 0 || chapterId in it.tap.going) }

    /**
     * [chapter]'s own tap, counted down where it was not before; null where its series has none left for it, or
     * [payees] charge now and it agreed to others.
     */
    @Synchronized
    fun take(chapter: TranslatedChapter, payees: Payees?): Tap? {
        endOthers(chapter.key.type, payees)
        val own = all().firstOrNull { it.isFor(chapter.key.type, chapter.owner.address) } ?: return null
        val tap = own.tap
        if (tap.going[chapter.chapterId] != chapter.address) {
            if (tap.left == 0 || chapter.address in tap.counted) return null
            val counted = tap.copy(left = tap.left - 1).counting(chapter)
            if (!save(all().map { if (it === own) own.with(counted) else it })) return null
        }
        return own.tapOn(chapter.chapterId, onChapter = false)
    }

    private fun Held.tapOn(chapterId: Long, onChapter: Boolean) = Tap(cutOffs, onChapter) { ending ->
        when (ending) {
            Tap.Ending.CLOSED -> over(tap.type, setOf(chapterId))
            Tap.Ending.UNSTORED, Tap.Ending.KEY_REFUSED -> end(cutOffs)
        }
    }

    /** The chapters of rows [chapterIds] are at their end, whole, deleted or waiting for Retry: no tap here is theirs. */
    @Synchronized
    fun over(type: StoredType, chapterIds: Collection<Long>) {
        val ids = chapterIds.toSet()
        val all = all()
        if (all.none { it.tap.type == type && it.tap.going.keys.any(ids::contains) }) return
        val next = all.map { if (it.tap.type == type) it.with(it.tap.copy(going = it.tap.going - ids)) else it }
        save(next.filter { it.tap.left > 0 || it.tap.going.isNotEmpty() })
    }

    @Synchronized
    private fun end(own: CutOffs) = keep { it.cutOffs !== own }

    /** Ends each of [type] that agreed to other engines than the [payees] that charge now, none included. */
    @Synchronized
    fun endOthers(type: StoredType, payees: Payees?) = keep { it.tap.type != type || it.tap.payees == payees?.joined }

    /** Ends the one on [series]; returns the rows of its chapters not at an end yet. */
    @Synchronized
    fun stop(type: StoredType, series: String): Set<Long> {
        val going = all().filter { it.isFor(type, series) }.flatMapTo(HashSet()) { it.tap.going.keys }
        keep { !it.isFor(type, series) }
        return going
    }

    /** Ends them all. */
    @Synchronized
    fun clear() = keep { false }

    private fun keep(which: (Held) -> Boolean) {
        val all = all()
        val kept = all.filter(which)
        if (kept.size != all.size) save(kept)
    }
}
