package reikai.translate.page

import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onCompletion
import reikai.translate.Answered
import reikai.translate.ChapterTranslationService
import reikai.translate.KeptNote
import reikai.translate.KeptPage
import reikai.translate.PartRead
import reikai.translate.PartResult
import reikai.translate.RunPlan
import reikai.translate.SoundMarks
import reikai.translate.SourceHold
import reikai.translate.SpendGate
import reikai.translate.TranslationStorage
import reikai.translate.TranslationSubject
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.fold
import java.util.concurrent.ConcurrentHashMap

/**
 * A manga page as a part of a run: its place, the keys its kept file and its read record are named by, its image read
 * again when its turn comes, so a long queue of pages holds no copies of the originals, the size it is decoded at, and
 * where it meets the slices above and below it in a strip ([Seams]). [legacyKey] and [legacyRecord] name its files as
 * they were kept before keys were made from what is sent, null for none; [goneKeys] its page as it was kept while a
 * font since gone was there, which is shown and never kept anew. Its record names no font.
 */
class MangaPart(
    val index: Int,
    /** Its original's hash, which its page is noted by ([PageNotes]). */
    val image: String,
    val key: String,
    val record: String,
    val width: Int,
    val height: Int,
    val seams: List<PageSeam> = emptyList(),
    val legacyKey: String? = null,
    val legacyRecord: String? = null,
    val goneKeys: List<String> = emptyList(),
    /** Its page's note as the chapter's units file holds it. */
    val note: KeptNote? = null,
    val read: suspend () -> ByteArray,
) {
    /**
     * This part with the page [note] names last among its [goneKeys] where it was kept under an engine or settings since
     * changed, not [under] these.
     */
    fun noted(note: KeptNote?, under: String): MangaPart {
        val earlier = note?.takeIf { it.under != under && it.key != key }
        return with(goneKeys + listOfNotNull(earlier?.key), note)
    }

    /** This part as kept under [gone] alone where not under its own key. */
    fun goneAs(gone: List<String>) = with(gone, note)

    /** Who answered its page as kept under [key], null where that is not noted. */
    fun answeredBy(key: String) = note?.takeIf { it.key == key }?.engine

    private fun with(gone: List<String>, note: KeptNote?) =
        MangaPart(index, image, key, record, width, height, seams, legacyKey, legacyRecord, gone, note, read)

    /**
     * This part with [legacy]'s keys, its seams' too, and [gone]'s pages, as where its files were kept before. Not
     * [gone]'s seam patches: a page lettered now is kept as this font's, so its seams are drawn in it too, free.
     */
    fun withKeptAs(legacy: MangaPart?, gone: List<MangaPart>): MangaPart {
        val old = seams.mapIndexed { i, seam ->
            val was = legacy?.seams?.get(i)
            PageSeam(
                seam.index,
                seam.key,
                seam.record,
                seam.atFoot,
                seam.other,
                seam.otherSize,
                was?.key,
                was?.record,
            )
        }
        return MangaPart(
            index,
            image,
            key,
            record,
            width,
            height,
            old,
            legacy?.key,
            legacy?.record,
            gone.map { it.key },
            read = read,
        )
    }
}

/**
 * Where a part meets another slice of its strip: kept under [index] ([Seams.index]) by [key] for its drawn patch and
 * [record] for its read, both naming the two pages; [atFoot] for the seam below the part; [other] reads the other page,
 * which decodes at [otherSize].
 */
class PageSeam(
    val index: Int,
    val key: String,
    val record: String,
    val atFoot: Boolean,
    val other: suspend () -> ByteArray,
    val otherSize: Pair<Int, Int>,
    val legacyKey: String? = null,
    val legacyRecord: String? = null,
)

/** A page beside the one made a part, for its seam: its [bytes] now, and [read] to read them again at its turn. */
class Neighbour(val bytes: ByteArray, val read: suspend () -> ByteArray)

/**
 * [pages] of [loader] in order, each read once and handed to [each] with the pages beside it, which a strip's page needs
 * for its seams; an archive read walks the archive from its start, so no page is read twice here.
 */
suspend fun eachWithNeighbours(
    loader: PageLoader,
    pages: List<ReaderPage>,
    each: suspend (page: ReaderPage, here: Neighbour, beside: (below: Boolean) -> Neighbour?) -> Unit,
) {
    suspend fun sliceAt(at: Int) = pages.getOrNull(at)?.let { page ->
        val read = suspend { loader.bytesOf(page) }
        Neighbour(read(), read)
    }
    var before: Neighbour? = null
    var here = sliceAt(0) ?: return
    for (at in pages.indices) {
        val after = sliceAt(at + 1)
        val above = before
        each(pages[at], here) { below -> if (below) after else above }
        before = here
        here = after ?: break
    }
}

/** A page as its part is named: its image's [hash], the [size] it decodes at, and [read] to read it at its turn. */
class Slice(val hash: String, val size: Pair<Int, Int>, val read: suspend () -> ByteArray)

/**
 * A manga chapter's pages as a [reikai.translate.TranslationRun] translates them: each read by [run]'s reader, its
 * text answered by the text engine unless the reader translated it as it read, then lettered and kept. [shown] gets
 * each page kept, found or drawn, and [failed] why a page failed.
 */
internal class MangaSubject(
    private val run: MangaPageTranslator.Plan.Run,
    parts: Flow<MangaPart>,
    override val partCount: Int,
    private val pages: MangaPageTranslator,
    /** The storage's current session, taken per batch, so what a run is paid for after a Clear is kept. */
    private val session: () -> TranslationStorage.Session,
    private val source: SourceHold,
    private val shown: (Int, ByteArray) -> Unit,
    private val failed: (ErrorCode?) -> Unit,
    /** A page shown until it is drawn anew ([MangaPageTranslator.previous]); a reader counts it apart from one kept. */
    private val shownBefore: (Int, ByteArray) -> Unit = shown,
) : TranslationSubject<MangaPart, PageRead> {

    override val parts = parts.onCompletion { if (it == null) fileNotes() }

    // The notes of pages kept whole that their chapter's file does not hold yet
    private val unfiled = ConcurrentHashMap<String, String>()
    private val under = PageNotes.underOf(run)

    // What this run asked about its pages' images, in whichever batch ([ImageAnswers])
    private val asked = mutableMapOf<String, ImageAnswers.Came>()

    // The pages drawn that the folder could not take, for a run that joined them
    private val unkept = ConcurrentHashMap<String, ByteArray>()

    override val plan = RunPlan(
        text = run.text,
        inReadingLanguage = run.mode == PageMode.OVERLAID,
        namesApart = true,
        // The chapter too, so a page two chapters share is still each one's own; not the backup ([RunPlan.key])
        key = "${run.chapter.key}|${run.decision}",
        engine = run.engine,
        reader = run.reader,
    )

    // Pages held through the models at once: as many as the heap holds, a tall strip often alone
    override fun joins(group: List<MangaPart>, part: MangaPart) =
        MangaPageTranslator.drawsTogether(group + part)

    // A reader that translates as it reads sends only a cleaned page's rewrite, which goes as before
    override fun follows(before: MangaPart, part: MangaPart) = !run.readsWhole && before.index == part.index - 1

    override fun partId(part: MangaPart) = "${part.index}.${part.key}"

    override fun place(part: MangaPart) = "${part.index}"

    override fun hold() = source.take()

    override suspend fun kept(part: MangaPart): PartResult? {
        val (kept, key) = keptAt(part)
        // The page it held before Translate again, or one of a first reading alone, is shown until it is drawn anew, and
        // counts as no page kept
        if (kept == KeptPage.None) {
            pages.previous(run, part, session()).fold({
                if (!PageMarks.isAsItWas(it)) shownBefore(part.index, it)
            }, {}, {})
        }
        return kept.fold(
            kept = { bytes ->
                shown(part.index, bytes)
                val by = part.answeredBy(key)
                // One an engine since changed kept stays noted as its own
                if (key == part.key || by == null) note(part, key, by ?: plan.engine)
                PartResult.Whole(emptyMap(), by ?: plan.engine)
            },
            none = { null },
            // Not told to [failed]: a part another run made is asked again only to be shown, and its result stands
            unknown = { PartResult.Failed(ErrorCode.STORAGE_FAILED) },
        )
    }

    // Its page and the key it is kept under, its own before one of a font or an engine since gone
    private suspend fun keptAt(part: MangaPart): Pair<KeptPage, String> {
        val own = pages.kept(run, part.goneAs(emptyList()), session())
        if (own != KeptPage.None) return own to part.key
        for (key in part.goneKeys) {
            val gone = pages.kept(run, part.goneAs(listOf(key)), session())
            if (gone != KeptPage.None) return gone to key
        }
        return own to part.key
    }

    override fun handed(part: MangaPart, by: TranslationSubject<*, *>): Boolean {
        val bytes = (by as? MangaSubject)?.unkept?.get(partId(part)) ?: return false
        shownBefore(part.index, bytes)
        return true
    }

    override suspend fun read(parts: List<MangaPart>, gate: SpendGate): List<PartRead<PageRead>> =
        pages.read(run, parts, session(), gate, asked, failed)

    // A reader that translates as it reads sends the text engine only a cleaned page's rewrite, and only of a page
    // it left no region of unanswered, which no rewrite makes whole; a page's read record holds its answers already
    override fun units(read: PageRead): List<String> = when {
        read.recorded -> emptyList()
        !run.readsWhole -> read.regions.map { it.original }
        run.rewrite == null || read.regions.any { MissedText.isLeftOut(it, run.to) } -> emptyList()
        // A line of sound marks handed back has no word to polish
        else -> read.regions.map { it.lettering }.filter { SoundMarks.answerTo(it, run.to) == null }
    }.filter { it.isNotBlank() }.distinct()

    // Read on Detect by an engine that only transcribes, a page in Hangul is told to the text engine as Korean. Only
    // Hangul settles it: a Japanese page can hold no kana (a title, a 轟), so ideographs alone stay the assumed language
    override fun from(read: PageRead) =
        if (run.led && run.shownFrom == ChapterTranslationService.AUTO &&
            read.regions.any { MissedText.isKorean(it.original) }
        ) {
            KOREAN
        } else {
            plan.text.from
        }

    private companion object {
        const val KOREAN = "ko"
    }

    override suspend fun apply(parts: List<Answered<MangaPart, PageRead>>, gate: SpendGate): List<PartResult> {
        val unfinished = mutableSetOf<Int>()
        val shownUnfinished = { index: Int, bytes: ByteArray ->
            unfinished += index
            shownBefore(index, bytes)
        }
        return pages.draw(run, parts, session(), gate, shown, shownUnfinished, { part, bytes ->
            unkept[partId(part)] = bytes
        }, failed).also { results ->
            parts.map { it.part }.zip(results).forEach { (part, result) ->
                // One kept as unfinished is noted too, so it is still shown, never counted, once the engine is changed
                when {
                    result is PartResult.Whole -> note(part, part.key, result.engine)
                    part.index in unfinished && !unkept.containsKey(partId(part)) -> note(part, part.key, plan.engine)
                }
            }
            fileNotes()
        }
    }

    private fun note(part: MangaPart, key: String, engine: String) {
        val note = KeptNote(under, key, engine)
        if (part.note == note) return
        unfiled[KeptNote.ofPage(part.index, part.image, cleaned = run.mode == PageMode.OVERLAID)] = note.encoded()
    }

    private suspend fun fileNotes() {
        val notes = unfiled.toMap().ifEmpty { return }
        unfiled -= notes.keys
        session().write(run.chapter, run.to, notes, run.text.stamp)
    }
}
