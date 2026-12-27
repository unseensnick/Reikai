package reikai.translate.page

import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.ImproveEnglish
import reikai.domain.translate.NameSpellings
import reikai.domain.translate.PromptStyle
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.TranslationSwitch
import reikai.novel.font.NovelFontManager
import reikai.novel.font.ReaderFontSource
import reikai.novel.font.readerFontSource
import reikai.translate.Answered
import reikai.translate.AskedChapters
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterTranslationResult
import reikai.translate.ChapterTranslationService
import reikai.translate.GlossarySwap
import reikai.translate.KeptPage
import reikai.translate.ModelsState
import reikai.translate.PageWrite
import reikai.translate.PaidRequests
import reikai.translate.PartRead
import reikai.translate.PartResult
import reikai.translate.Payees
import reikai.translate.SeriesLanguage
import reikai.translate.SeriesTranslationSettings
import reikai.translate.SoundMarks
import reikai.translate.SourceHold
import reikai.translate.SpendGate
import reikai.translate.Stopped
import reikai.translate.TranslatedChapter
import reikai.translate.TranslatedSeries
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.TranslationRun
import reikai.translate.TranslationSegments
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStorage
import reikai.translate.TranslationSubject
import reikai.translate.engine.AiContract
import reikai.translate.engine.EngineRole
import reikai.translate.engine.LearnedName
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.engine.answeredUnder
import reikai.translate.engine.logTranslationFailure
import reikai.translate.fold
import reikai.translate.learnFound
import reikai.translate.of
import reikai.translate.page.free.Detection
import reikai.translate.page.free.FreePageReader
import reikai.translate.page.free.TextDetector
import reikai.translate.page.image.Raster
import reikai.translate.page.letter.LetterPainter
import reikai.translate.page.model.PageModel
import reikai.translate.page.model.PageModels
import reikai.translate.standingKey
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Translates a manga chapter's pages on the phone, the reader and the background queue alike: planned by the rules a
 * novel chapter is (the switch, the languages, the engine), each page kept as a file by a key of what decides its
 * pixels, so a page already done is never read again and Translate again does it anew.
 */
@Inject
@SingleIn(AppScope::class)
class MangaPageTranslator(
    private val context: Context,
    private val planning: TranslationPlanning,
    private val seriesSettings: SeriesTranslationSettings,
    private val languages: SeriesLanguage,
    private val models: PageModels,
    private val fonts: NovelFontManager,
    private val storage: TranslationStorage,
    private val glossary: GlossaryRepository,
    private val paid: PaidRequests,
) {

    sealed interface Plan {
        /** Not translated, and why; [inReadingLanguage] for a scanlation already in it, left as written. */
        data class Skip(val status: TranslationStatus, val inReadingLanguage: Boolean = false) : Plan

        /**
         * Translated from [from] into [to] by [engine], read by [reader] (null for the phone's own models, else an
         * engine that reads images and translates as it reads) and lettered in [font] (blank for the bundled one);
         * [decision] is all but a page's own image that decides its pixels.
         */
        data class Run(
            val chapter: TranslatedChapter,
            val from: String,
            val to: String,
            val engine: String,
            val font: String,
            val decision: String,
            /** The job a page's text goes through: its translation, or a cleaned page's rewrite. */
            val text: ChapterJobSpec,
            val reader: TranslationEngine? = null,
            /** What decides the reader's answers beyond the image and the question ([ImageAnswers]). */
            val readKey: String = "",
            /** Whether [reader] is led by the phone's detector and only transcribes, for the text engine to translate. */
            val led: Boolean = false,
            /** The engines reading and translating the pages use, which decide whether they may charge. */
            val roles: Set<EngineRole> = EngineRole.TEXT_WITH_BACKUP,
            /** The engines that charge for this chapter, when only a chapter asked for on them is read
             *  ([AskedChapters]); null when none charges. */
            val payees: Payees? = null,
            /** [PageMode.OVERLAID] for a scanlation in the reading language, whose leftover original text is cleaned. */
            val mode: PageMode = PageMode.RAW,
            /**
             * The series' glossary, whose names respell a cleaned page's English as it is lettered. Not in [decision]:
             * a page cleaned before a name changed keeps its spelling until its chapter is translated again, so an
             * edit never reads a page again unasked.
             */
            val names: List<GlossaryTerm> = emptyList(),
            /** Improve English's rewrite of a cleaned page's English, by the text engine; null to letter it as read. */
            val rewrite: TranslationPrompt? = null,
            /**
             * Whether Check readings runs: an engine reader on a raw page, with its models here. Not in [decision]:
             * a page read before keeps its reading, so turning it on never reads, or pays for, a kept page again.
             */
            val checks: Boolean = false,
            /** The language the reader line names: [from], or auto when an engine reader read whatever was there. */
            val shownFrom: String = from,
            /** The part of [decision] that decides a page's read, which its kept read record is named by. */
            val readDecision: String = decision,
            /** Whether a raw page [reader] translates as it reads learns the names it meets into the series' glossary. */
            val learnNames: Boolean = false,
            /** [reader]'s settings as planned, which an answer must still be under to be kept ([answeredUnder]). */
            val readerKey: String? = reader?.cacheKey,
            /** The kinds of text lettered, every one on a cleaned page; in [decision] but not [readDecision]. */
            val kinds: Set<RegionKind> = RegionKind.entries.toSet(),
            /** The font drawn lettering's English is set in, blank for the bundled one; in [decision]. */
            val drawnFont: String = "",
            /** The user's own instructions a whole-page reader is told with its questions; blank for none. */
            val instructions: String = "",
            /** The font captions are lettered in, blank for [font]; in [decision]. */
            val captionFont: String = "",
            /**
             * The text detector's threshold. Not in [decision]: a page read before keeps its reading, so a change never
             * reads, or pays for, a kept page again; Translate again reads a chapter under it.
             */
            val findText: Float = TextDetector.THRESHOLD,
            /** How far the erase grows past the text, 1 as it always has; in [decision] unless 1. */
            val eraseGrow: Double = 1.0,
            /**
             * [decision], [readDecision] and [readKey] as they were made before keys were made from what is sent, with
             * the chapter's old epoch, so a page kept or a question answered then is found and kept anew; null for none.
             */
            val legacyDecision: String? = null,
            val legacyReadDecision: String? = null,
            val legacyReadKey: String? = null,
            /**
             * Each decision with its read decision, today's and the old epoch's, as a font since gone gave them: a page
             * kept so is shown as it is, and never kept under [decision], which is the bundled font's.
             */
            val goneDecisions: List<Pair<String, String>> = emptyList(),
            /**
             * How the merged series spells the names of a page as it is drawn. In no decision, or a name learned part way
             * would start the chapter over: only the key of a page it changes tells it ([keyOf]).
             */
            val spellings: NameSpellings = NameSpellings(),
        ) : Plan {
            /** Whether [reader] finds the bubbles itself, translating them as it reads. */
            val readsWhole get() = reader != null && !led

            /** The engine that wrote the English, which shortens a cramped line; none that takes no prompt. */
            val shortens get() = (reader?.takeIf { readsWhole } ?: text.engine).takeIf { it.takesPrompt }

            /** Its [reikai.translate.RunPlan.key]: the chapter too, so a page two chapters share is still each one's own. */
            val runKey get() = "${chapter.key}|$decision"

            /**
             * Its [reikai.translate.QueuePlan.Run.key]. A whole-page reader is told the user's own names, which [decision]
             * leaves out so an edit reads no kept page again: the pages still to be read start over under them. Names it
             * learns count for nothing, or a chapter would start over as it learns. The text engine then writes only a
             * cleaned page's rewrite, so its backup decides no other page.
             */
            val standingKey: String
                get() = if (readsWhole) {
                    standingKey(runKey, text.backup.takeIf { rewrite != null }, text.usersTerms)
                } else {
                    standingKey(runKey, text.backup)
                }
        }
    }

    /**
     * What translating [chapter] of [manga] would do, or why it is not translated. [keptOnly] for a run that asks no
     * engine (an export): it needs none that can translate, or read, the chapter now, so it starts no model download and
     * finds what one since changed kept. Either is recorded as
     * its pages' newest plan, so a page it draws again after a draw change is kept; a run under way on the same
     * settings plans the same decision, so it keeps its pages. Not [recorded], for a run seeing whether its own plan
     * stands, it is no page's plan: recorded, a changed one would refuse the pages that run is drawing.
     */
    suspend fun plan(manga: Manga, chapter: Chapter, keptOnly: Boolean = false, recorded: Boolean = true): Plan {
        // Before the settings are read, so a plan begun later than another wins whichever records first
        val stamp = storage.planStamp()
        val global = planning.global()
        val pages = global.manga
        if (!global.isOn || !TranslationSwitch.translates(manga.viewerFlags, pages.translate)) {
            return Plan.Skip(TranslationStatus.Off)
        }
        val noEngine = TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE)
        if (global.engine == null && !keptOnly) return Plan.Skip(noEngine)
        val selected = global.readsAs
        val series = EntryId.Manga(manga.id)
        val from = languages.of(manga, seriesSettings.of(series)?.sourceLanguage, global.sourceLanguage)
        val to = planning.target()
        // A scanlation in the reading language is only cleaned of its leftover original text, and only for a series
        // switched on by hand, never by the manga default, since most have nothing to clean and each page may cost
        val cleans = ChapterTranslationService.sameLanguage(from, to)
        if (cleans && TranslationSwitch.ofFlags(manga.viewerFlags) != true) {
            return Plan.Skip(TranslationStatus.Off, inReadingLanguage = true)
        }
        if (pages.reader is PageReaderSetup.Unavailable && !keptOnly) return Plan.Skip(noEngine)
        val byEngine = pages.reader as? PageReaderSetup.Engine
        val reader = byEngine?.selected?.engine
        // Led by the phone's detector, the engine only transcribes, and the text engine translates
        val led = byEngine?.leads == true
        // Only an engine finding the bubbles itself reads any language, and translates it as it reads; cleaning needs
        // one, since it reads the English already lettered there
        val readsWhole = reader != null && !led
        val unreadable = TranslationStatus.Original(TranslationStatus.Reason.UNREADABLE_LANGUAGE)
        if (cleans && !readsWhole && !keptOnly) return Plan.Skip(unreadable, inReadingLanguage = true)
        // The phone's own reader reads Japanese alone; an engine it leads transcribes any original script
        val readable = if (led) MissedText.isWrittenInOriginal(from) else from.substringBefore('-') == JAPANESE
        if (!readsWhole && from != ChapterTranslationService.AUTO && !readable && !keptOnly) {
            return Plan.Skip(unreadable)
        }
        val engineFrom = if (from == ChapterTranslationService.AUTO) JAPANESE else from
        if (!readsWhole &&
            !keptOnly
        ) {
            TranslationPlanning.notReady(selected.engine, engineFrom, to)?.let { return Plan.Skip(it) }
        }
        val translated = translatedChapter(manga, chapter)
        // Its units are stamped as the epochs are read; [stamp], taken before any setting, orders its pages
        val matched =
            seriesSettings.matched(translated.owner, storage::planStamp) as? SeriesTranslationSettings.Matched.Read
                ?: return Plan.Skip(TranslationPlanning.FOLDER_UNREADABLE)
        val own = matched.settings
        // The user's prompt says how to translate; what a page's units are is said after it, where no edit reaches
        val userPrompt = TranslationPlanning.prompt(global, own?.promptId)
        val prompt = userPrompt.let { it.copy(text = it.text + PAGE_LETTERING) }
        val spec =
            planning.spec(global, selected, translated, emptyList(), engineFrom, to, own, prompt, false, matched.legacy)
                .stamped(matched.stamp)

        // A font that has gone is drawn in the bundled one, so its pages are kept as that one's, or they would stay in it
        // once the font is back
        suspend fun drawnIn(font: String) = font.takeUnless { it.isNotBlank() && fonts.isGone(it) }.orEmpty()
        val font = drawnIn(pages.font)
        val drawnFont = drawnIn(pages.drawnFont)
        val captionFont = drawnIn(pages.captionFont)
        // A cleaned page's English rewritten by the text engine, whose wording and kept names then decide its pixels
        val rewrite = if (cleans && selected.engine.takesPrompt) {
            ImproveEnglish.prompt(global.prompts, global.improveEnglish, own, chapter.url, chapter.scanlator)
        } else {
            null
        }
        val rewriteSpec = rewrite?.let {
            planning.spec(global, selected, translated, emptyList(), to, to, own, it, true, matched.legacy).stamped(
                matched.stamp,
            )
        }
        if (rewriteSpec != null &&
            !keptOnly
        ) {
            TranslationPlanning.notReady(selected.engine, to, to)?.let { return Plan.Skip(it) }
        }
        // An engine finding the bubbles translates too, so the text engine and the glossary decide nothing there; the
        // user's instructions shape only pages read after an edit, as names do, never a kept one (each question is keyed
        // by its text). Read once, so the decision, the read key and the check on each answer name the same settings
        val readerKey = reader?.cacheKey

        // What decides a page's text, read off the request it goes out in as a unit's key is, with the user's terms
        // whole since a page's text is unknown before it is read; or, with [epoch], as pages were keyed before that
        fun translatedBy(epoch: String?): List<String> {
            fun textOf(job: ChapterJobSpec) = if (epoch == null) {
                job.sentInputs
            } else {
                listOf(job.engineKey, Hash.sha256(job.prompt.orEmpty())) + listOf(engineFrom, to, epoch).takeIf {
                    job === spec
                }.orEmpty()
            } + Hash.sha256(job.usersTerms)
            val byText = textOf(spec)
            val rewrittenBy = rewriteSpec?.let { listOf(IMPROVED) + textOf(it) }.orEmpty()
            return when {
                reader == null -> byText
                led -> byText + listOf(LED, readerKey.orEmpty())
                else -> listOfNotNull(readerKey.orEmpty(), to, epoch) +
                    listOfNotNull(PageMode.OVERLAID.name.takeIf { cleans }) +
                    rewrittenBy
            }
        }
        // A cleaned page's text is the scanlation's lettering whatever it was drawn as, so it is all cleaned; a raw
        // page letters the series' own kinds where it has them
        val kinds = if (cleans) RegionKind.entries.toSet() else own?.pageKinds?.let(RegionKind::ofStored) ?: pages.kinds
        fun decisionsBy(epoch: String?, font: String, drawnFont: String, captionFont: String) = decisions(
            READ_VERSION,
            DRAW_VERSION,
            font,
            drawnFont,
            kinds,
            translatedBy(epoch),
            captionFont,
            pages.eraseGrow,
        )
        val (readDecision, decision) = decisionsBy(null, font, drawnFont, captionFont)
        val legacy = spec.legacyEpoch?.let { decisionsBy(it, font, drawnFont, captionFont) }
        val gone = listOf(null, spec.legacyEpoch).distinct()
            .map { decisionsBy(it, pages.font, pages.drawnFont, pages.captionFont) }
            .filter { it.second != decision && it != legacy }
            .map { (read, drawn) -> drawn to read }
        val name = (reader?.takeIf { readsWhole } ?: selected.engine).name
        val mode = if (cleans) PageMode.OVERLAID else PageMode.RAW
        val names = if (cleans) glossary.terms(StoredType.MANGA, manga.id) else emptyList()
        val checks = byEngine?.checks == PageReaderSetup.Checks.ON && !cleans
        val roles = global.mangaRoles(cleans, rewrites = rewriteSpec != null)
        if (recorded) storage.planPages(translated, to, decision, stamp)
        return Plan.Run(
            translated,
            engineFrom,
            to,
            name,
            font,
            decision,
            rewriteSpec ?: spec,
            reader,
            // Not the font or the versions: a page read or drawn again asks only a question it never asked; the series
            // too, as a question lists its names
            listOf(readerKey.orEmpty(), spec.seriesKey).joinToString("\u0000"),
            led,
            roles,
            global.payees(roles),
            mode,
            names,
            rewrite,
            checks,
            if (reader != null && from == ChapterTranslationService.AUTO) from else engineFrom,
            readDecision,
            // As a novel's translation learns them, unless the series turns it off; a cleaned page's are English already
            reader != null && !led && !cleans && own?.learnNames != false,
            readerKey,
            kinds,
            drawnFont,
            instructions(global, userPrompt, from, to),
            captionFont,
            pages.findText,
            pages.eraseGrow,
            legacy?.second,
            legacy?.first,
            spec.legacyEpoch?.let { listOfNotNull(readerKey, it).joinToString("\u0000") },
            gone,
            // A scanlation's English is respelled by the user's own names alone, its page holding no original
            if (cleans) NameSpellings() else planning.spellings.of(series, to),
        )
    }

    // A whole-page reader is told the user's own prompt and style choices; for the built-in prompt only the choices, its
    // own words being about novels, so a default user's questions, and the answers kept under them, stay as they were
    private fun instructions(global: TranslationPlanning.Global, prompt: TranslationPrompt, from: String, to: String) =
        if (prompt.text == TranslationPrompt.TRANSLATE_TEXT) {
            global.style.on("", prose = false).trim()
        } else {
            AiContract.filled(global.style.on(prompt.text, prose = false), from, to)
        }

    /**
     * Every engine that would charge for a manga chapter now, for a tap in the reader to agree to. A plan bills some of them
     * ([Plan.Run.payees], its roles being some of [ROLES]), which the tap covers ([TranslationPlanning.covers]).
     */
    fun payees(): Payees? = planning.readerPayees(ROLES)

    /** Whether the page models are all on the device. */
    fun modelsReady(): Boolean = models.missingBytes() == 0L

    /** Where the page models stand, which a chapter waiting on them shows. */
    val modelsState: Flow<ModelsState> get() = models.state

    /**
     * One page of [run]'s chapter, [image] its original's bytes, which [read] reads again at its turn. Off the main
     * thread: it decodes the page's size and hashes all of its bytes, which a reader feeding pages would stall on.
     */
    suspend fun part(
        run: Plan.Run,
        index: Int,
        image: ByteArray,
        read: suspend () -> ByteArray,
        neighbour: suspend (below: Boolean) -> Neighbour?,
    ): MangaPart {
        val (size, whole) = withContext(Dispatchers.Default) { sizeOf(image) }
        val (width, height) = size
        // Only a strip has seams, so a page of any other book never waits on the pages beside it; and only one decoded
        // whole, whose size is exact, as a seam's band and its record must be, where a shrunk one may round a pixel apart
        val beside = if (whole && StripTiles.isStrip(width, height)) {
            listOf(neighbour(false), neighbour(true))
        } else {
            emptyList()
        }
        return withContext(Dispatchers.Default) {
            fun slice(n: Neighbour?) = n?.let {
                val (otherSize, otherWhole) = sizeOf(it.bytes)
                Slice(Hash.sha256(it.bytes), otherSize, it.read).takeIf { otherWhole }
            }
            val page = Slice(Hash.sha256(image), width to height, read)
            val above = slice(beside.getOrNull(0))
            val below = slice(beside.getOrNull(1))
            partUnder(run, index, page, above, below)
        }
    }

    // The size a page decodes at, and whether it decodes whole, unshrunk
    private fun sizeOf(image: ByteArray): Pair<Pair<Int, Int>, Boolean> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
        val sample = sampleOf(bounds.outWidth, bounds.outHeight)
        return (bounds.outWidth / sample to bounds.outHeight / sample) to (sample == 1)
    }

    // One model at a time across the reader and the queue, as a small phone holds no more, reads ahead of draws, and
    // the heap shared out between a draw and the reads waiting on an engine beside it
    private val phone = PhoneLock()
    private val shares = HeapShares(Runtime.getRuntime().maxMemory() - RESERVE)

    /**
     * [run]'s chapter as the parts of one [reikai.translate.TranslationRun]: [parts] of [count] pages, read again from
     * [source], each kept and handed to [shown] as it is done, [failed] told why a page failed.
     */
    fun subject(
        run: Plan.Run,
        parts: Flow<MangaPart>,
        count: Int,
        source: SourceHold,
        shown: (Int, ByteArray) -> Unit,
        failed: (ErrorCode?) -> Unit,
        // A page shown until drawn anew ([previous]); counted apart from a page kept
        shownBefore: (Int, ByteArray) -> Unit = shown,
    ): TranslationSubject<MangaPart, *> =
        MangaSubject(run, parts, count, this, storage::session, source, shown, failed, shownBefore)

    /** [part]'s kept file under [run]; its bytes are empty for a page left as it was. */
    internal suspend fun kept(run: Plan.Run, part: MangaPart, session: TranslationStorage.Session): KeptPage =
        keptAt(run, part, session).first

    /**
     * [kept] with the key it is kept under. None for a page kept in another spelling than [run]'s, which is drawn again
     * from its record, asking nothing. One with no record to be read stands as it is, or it would be paid for again, as
     * does one of a font since gone, which nothing can draw again.
     */
    internal suspend fun keptAt(
        run: Plan.Run,
        part: MangaPart,
        session: TranslationStorage.Session,
    ): Pair<KeptPage, String> {
        if (run.spellings.isEmpty) {
            val plain = plainAt(run, part, session)
            // Never kept in another spelling, it is no page kept, whatever its record holds
            if (plain.first != KeptPage.None || part.otherSpellings(run, session).isEmpty()) return plain
        }
        var isUnread = false
        val read = try {
            recordedRead(run, part, session)
        } catch (e: TranslationFailure) {
            if (e.code != ErrorCode.STORAGE_FAILED) throw e
            isUnread = true
            null
        }
        if (read == null) {
            val plain = plainAt(run, part, session)
            val held = if (plain.first == KeptPage.None) otherSpelling(run, part, session) ?: plain else plain
            // With a record that may hold the page, none found is no word that it was never read
            return if (isUnread && held.first == KeptPage.None) KeptPage.Unknown to part.key else held
        }
        val suffix = run.spellings.suffixOf(read.regions, run.to)
        val own = if (suffix.isEmpty()) {
            plainAt(run, part, session)
        } else {
            heldAt(run, part, part.key + suffix, session)
        }
        return own?.takeIf { it.first != KeptPage.None }
            ?: part.goneKeys.firstNotNullOfOrNull { heldAt(run, part, it, session) }
            ?: otherSpelling(run, part, session, part.goneKeys)
            ?: (KeptPage.None to part.key + suffix)
    }

    // Its page kept in any other spelling of one of [plain], which a run planned with other names may have put in place
    // of this one's
    private suspend fun otherSpelling(
        run: Plan.Run,
        part: MangaPart,
        session: TranslationStorage.Session,
        plain: List<String> = listOf(part.key) + part.goneKeys,
    ) = part.otherSpellings(run, session, plain).firstNotNullOfOrNull { heldAt(run, part, it, session) }

    private suspend fun MangaPart.otherSpellings(
        run: Plan.Run,
        session: TranslationStorage.Session,
        plain: List<String> = listOf(key) + goneKeys,
    ) = session.pageKeys(run.chapter, run.to, index).filter { it !in plain && plainKeyOf(it) in plain }

    // Its page under [key] alone, null for none
    private suspend fun heldAt(run: Plan.Run, part: MangaPart, key: String, session: TranslationStorage.Session) =
        session.readPage(run.chapter, run.to, part.index, key, null, run.text.stamp, run.decision)
            .takeIf { it != KeptPage.None }?.let { it to key }

    // Its page as an unmerged series keeps it, its own key before one of a font or an engine since gone
    private suspend fun plainAt(
        run: Plan.Run,
        part: MangaPart,
        session: TranslationStorage.Session,
    ): Pair<KeptPage, String> {
        val own = pageAt(run, part.goneAs(emptyList()), session)
        if (own != KeptPage.None) return own to part.key
        for (key in part.goneKeys) {
            val gone = pageAt(run, part.goneAs(listOf(key)), session)
            if (gone != KeptPage.None) return gone to key
        }
        return own to part.key
    }

    private suspend fun pageAt(run: Plan.Run, part: MangaPart, session: TranslationStorage.Session): KeptPage =
        session.readPage(
            run.chapter,
            run.to,
            part.index,
            part.key,
            part.legacyKey,
            run.text.stamp,
            run.decision,
            part.goneKeys,
        )

    /** [kept] in the session now, for a reader serving kept pages while no model or engine is ready to read more. */
    suspend fun keptPage(run: Plan.Run, part: MangaPart): KeptPage = kept(run, part, storage.session())

    /**
     * [part] as its chapter kept it before Translate again marked it, else as a first reading whose second was cut off
     * lettered it, else in the spelling it was kept in, none where it is neither: shown until the page is drawn anew,
     * never counted as kept.
     */
    internal suspend fun previous(run: Plan.Run, part: MangaPart, session: TranslationStorage.Session): KeptPage {
        val spelled = part.otherSpellings(run, session)
        val gone = part.goneKeys + spelled
        val held = session.previousPage(run.chapter, run.to, part.index, part.key, part.legacyKey, gone)
        val respells = !run.spellings.isEmpty || spelled.isNotEmpty()
        return if (held == KeptPage.None && respells) whole(run, part, session) else held
    }

    private suspend fun whole(run: Plan.Run, part: MangaPart, session: TranslationStorage.Session): KeptPage {
        val gone = part.goneKeys + part.otherSpellings(run, session)
        return session.wholePage(run.chapter, run.to, part.index, part.key, part.legacyKey, gone)
    }

    /** [previous] in the session now, for a reader serving kept pages. */
    suspend fun previousPage(run: Plan.Run, part: MangaPart): KeptPage = previous(run, part, storage.session())

    internal suspend fun read(
        run: Plan.Run,
        parts: List<MangaPart>,
        session: TranslationStorage.Session,
        gate: SpendGate,
        asked: MutableMap<String, ImageAnswers.Came> = mutableMapOf(),
        failed: (ErrorCode?) -> Unit,
    ): List<PartRead<PageRead>> = withIOContext {
        // Due from the start, so a draw beginning beside it, as the group before this one is drawn, lets it ask first
        val due = phone.due()
        try {
            // Before any model loads, so a chapter nobody wants costs the phone nothing either
            gate.check()
            // A page read before under what decides its read is drawn from its record, asking nothing and loading
            // no model
            val recorded = parts.map { part ->
                orUnreadable(failed, { unreadablePart }) { recordedRead(run, part, session)?.let { PartRead.Ok(it) } }
            }
            val unread = parts.filterIndexed { i, _ -> recorded[i] == null }
            // A page with nothing kept is read anew, which a caller who agreed to pay nothing never has done
            val reads = if (unread.isEmpty()) {
                emptyList()
            } else if (gate.keptOnly) {
                unread.map { PartRead.NotAsked }
            } else {
                // A seam whose record the folder cannot read fails the batch before its bands are paid for
                orUnreadable(failed, {
                    unread.map { unreadablePart }
                }) { readPages(run, unread, session, gate, due, asked, failed) }
            }
            var next = 0
            recorded.map { it ?: reads[next++] }.map { read ->
                // Lettered from what it has, but what cut it off meets every later page too
                val ends = (read as? PartRead.Ok)?.let { ok ->
                    ok.read.cutOff?.code?.takeIf { it in TranslationRun.FATAL } ?: ok.ends
                }
                if (ends == null) read else PartRead.Ok(read.read, ends)
            }
        } finally {
            due.done()
        }
    }

    /**
     * [parts] read as one batch with the bands of their seams not yet kept ([Seams]), each band once though both its
     * pages are in the batch, so the models load once for all of it. Each part's read then carries its seams' crossing
     * regions, placed past its edge, less the halves of them it read alone, so no engine answers them; a seam that
     * cannot be read is text left unread on both its pages ([Seams.unread]). One short of its text, or not stored, is
     * kept no record of and leaves its pages short with it.
     */
    private suspend fun readPages(
        run: Plan.Run,
        parts: List<MangaPart>,
        session: TranslationStorage.Session,
        gate: SpendGate,
        due: PhoneLock.Due,
        asked: MutableMap<String, ImageAnswers.Came>,
        failed: (ErrorCode?) -> Unit,
    ): List<PartRead<PageRead>> {
        val seams = parts.flatMap { part -> part.seams.map { part to it } }.distinctBy { (_, seam) -> seam.record }
        val kept = seams.associate { (part, seam) -> seam.record to keptSeam(run, part, seam, session) }
        val unkept = seams.filter { (_, seam) -> kept[seam.record] == null }
        var reads = emptyList<PartRead<PageRead>>()
        val readOf = { index: Int ->
            (reads.getOrNull(parts.indexOfFirst { it.index == index }) as? PartRead.Ok)?.read
        }
        val first = claimedRead(run, unkept, session, readOf) { bands ->
            val read = readWithBands(run, parts, bands, session, gate, due, asked, failed)
            reads = read.take(parts.size)
            read.drop(parts.size)
        }
        var crossing = kept + first.crossing
        var waiting = first.theirs
        // Only once this run's own bands are kept, so no run waits on one waiting on it. A band its claimer kept none
        // of is read here after all, claimed as any band is, for a page of this run read to letter it
        while (waiting.isNotEmpty()) {
            waiting.forEach { (_, seam) -> readingSeams[claimOf(run, seam)]?.await() }
            val taken = waiting.associate { (part, seam) -> seam.record to keptSeam(run, part, seam, session) }
                .filterValues { it != null }
            crossing = crossing + taken
            val left = waiting.filter { (_, seam) ->
                seam.record !in taken &&
                    parts.indices.any { i ->
                        reads[i] is PartRead.Ok && parts[i].seams.any { it.record == seam.record }
                    }
            }
            if (left.isEmpty()) break
            val again = claimedRead(run, left, session, readOf) { bands ->
                val retake = phone.due()
                try {
                    readWithBands(run, emptyList(), bands, session, gate, retake, asked, failed)
                } finally {
                    retake.done()
                }
            }
            crossing = crossing + again.crossing
            waiting = again.theirs
        }
        return parts.mapIndexed { i, part -> withSeams(part, reads[i], crossing) }
    }

    /** A seam's crossing [regions], in its band's own fractions; [unkept] the band's read where no record keeps it. */
    private class Crossing(val regions: List<PageRegion>, val unkept: PageRead? = null)

    /** What [claimedRead] settled: the crossing regions of the bands it claimed, and the bands another run holds. */
    private class Claimed(val crossing: Map<String, Crossing?>, val theirs: List<Pair<MangaPart, PageSeam>>)

    /**
     * [bands] claimed for [run] so no two runs pay for one: a band another run is reading is left to it
     * ([Claimed.theirs]), one kept since it was looked for is taken, and the rest go to [read] together and are kept,
     * each claim let go as soon as its band is, so a run waiting on one waits on no other. [read] runs even with none,
     * and [readOf] then has the pages read beside them, by index.
     */
    private suspend fun claimedRead(
        run: Plan.Run,
        bands: List<Pair<MangaPart, PageSeam>>,
        session: TranslationStorage.Session,
        readOf: (Int) -> PageRead?,
        read: suspend (List<Pair<MangaPart, PageSeam>>) -> List<PartRead<PageRead>>,
    ): Claimed {
        val mine = bands.associateWith { CompletableDeferred<Unit>() }
        fun release(band: Pair<MangaPart, PageSeam>) {
            readingSeams.remove(claimOf(run, band.second), mine.getValue(band))
            val _ = mine.getValue(band).complete(Unit)
        }
        val (claimed, theirs) = bands.partition {
            readingSeams.putIfAbsent(claimOf(run, it.second), mine.getValue(it)) == null
        }
        try {
            // A run that kept the band since it was looked for has let its claim go: its record is taken, not read
            val late = claimed.associate { (part, seam) -> seam.record to keptSeam(run, part, seam, session) }
                .filterValues { it != null }
            val unread = claimed.filter { (_, seam) -> seam.record !in late }
            claimed.filter { (_, seam) -> seam.record in late }.forEach(::release)
            val reads = read(unread)
            val crossing = late + unread.mapIndexed { k, band ->
                val kept = keepSeam(run, band.first, band.second, reads[k], session, readOf)
                (band.second.record to kept).also { release(band) }
            }
            return Claimed(crossing, theirs)
        } finally {
            claimed.forEach(::release)
        }
    }

    // A band's claim, by chapter, target and record ([readingSeams])
    private fun claimOf(run: Plan.Run, seam: PageSeam) = "${run.chapter.key}|${run.to}|${seam.record}"

    /**
     * [parts] and then [bands] read as one batch, so the models load once for all of it. A band whose seam's line holds
     * no detected text is its detected text alone ([Seams.hasText]), and one whose two pages are both in the batch is
     * asked nothing when both their reads failed, since neither page could letter it.
     */
    private suspend fun readWithBands(
        run: Plan.Run,
        parts: List<MangaPart>,
        bands: List<Pair<MangaPart, PageSeam>>,
        session: TranslationStorage.Session,
        gate: SpendGate,
        due: PhoneLock.Due,
        asked: MutableMap<String, ImageAnswers.Came>,
        failed: (ErrorCode?) -> Unit,
    ): List<PartRead<PageRead>> {
        val batch = parts.map { it.index }.toSet()
        val cuts = Cuts(bands)
        return readRasters(
            run,
            parts.size + bands.size,
            { i ->
                parts.getOrNull(i)?.let { it.width.toLong() * it.height }
                    ?: bands[i - parts.size].let { (part, seam) -> bandPixels(part, seam, batch) }
            },
            { i ->
                // Before each page, since the phone's own reader asks no engine whose gate would stop it part way
                gate.check()
                parts.getOrNull(i)?.let { cuts.page(it) } ?: bands[i - parts.size].let { (p, s) -> cuts.band(p, s) }
            },
            session,
            gate,
            due,
            asked,
            failed,
            asks = { i, found ->
                i < parts.size ||
                    bands[i - parts.size].let { (part, seam) -> Seams.hasText(found.lines, bandOf(part, seam).first) }
            },
            needs = { i ->
                bands.getOrNull(i - parts.size)?.let { (part, seam) ->
                    listOf(part.index, otherIndex(part, seam)).map { page -> parts.indexOfFirst { it.index == page } }
                        .takeIf { pages -> pages.none { it < 0 } }
                }.orEmpty()
            },
        )
    }

    // [read] with [part]'s seams' [crossing] regions placed on it, or failed where its run ended before a seam was kept
    private fun withSeams(
        part: MangaPart,
        read: PartRead<PageRead>,
        crossing: Map<String, Crossing?>,
    ): PartRead<PageRead> {
        if (read !is PartRead.Ok || part.seams.isEmpty()) return read
        val placed = part.seams.flatMap { seam ->
            val (line, height) = bandOf(part, seam)
            val regions = crossing[seam.record] ?: return PartRead.Failed(null)
            regions.regions.map { Seams.onPage(it, height, line, part.height, above = seam.atFoot) }
        }
        val own = Seams.own(read.read.regions + placed, part.seams.map { it.atFoot })
        val unkept = part.seams.mapNotNull { seam -> crossing[seam.record]?.unkept?.let { seam.record to it } }
        return PartRead.Ok(
            PageRead(
                own + placed,
                read.read.core,
                read.read.recorded,
                read.read.cutOff ?: unkept.firstNotNullOfOrNull { (_, band) -> band.cutOff },
                unkept.associate { (record, band) -> record to band.core },
                read.read.refused ?: unkept.firstNotNullOfOrNull { (_, band) -> band.refused },
            ),
            read.ends,
        )
    }

    // A seam's crossing regions as its kept record holds them; null where it reads again
    private suspend fun keptSeam(
        run: Plan.Run,
        part: MangaPart,
        seam: PageSeam,
        session: TranslationStorage.Session,
    ): Crossing? =
        session.keptRecord(run, seam.index, seam.record, seam.legacyRecord)
            ?.let { PageRecord.decode(it, part.width, bandOf(part, seam).second) }
            // Asked again by the page's own rule ([read]): a region left unanswered while its kind was left as drawn
            ?.takeUnless { read -> read.regions.any { holdsBack(run, it) } }
            ?.let { Crossing(it.regions) }

    // A band's [read] kept as its seam's record, unless another run kept one first, whose regions it takes, so both
    // pages letter one reading; one short of its text is handed on unkept, as is one the folder could not take, and one
    // not read at all, as text left unread with why. Null where its run ended
    private suspend fun keepSeam(
        run: Plan.Run,
        part: MangaPart,
        seam: PageSeam,
        read: PartRead<PageRead>,
        session: TranslationStorage.Session,
        readOf: (Int) -> PageRead?,
    ): Crossing? {
        val (line, height) = bandOf(part, seam)
        if (read !is PartRead.Ok) {
            val why = (read as? PartRead.Failed)?.code?.let {
                TranslationFailure("A strip's seam could not be read", it)
            }
            // No marks to erase by, as nothing on it is drawn ([patchesOf])
            return listOf(Seams.unread(height, line)).let { Crossing(it, PageRead(it, BooleanArray(0), cutOff = why)) }
        }
        val regions = Seams.crossing(read.read.regions, height, line)
        val short = read.read.takeIf { it.cutOff != null || regions.any { region -> holdsBack(run, region) } }
        return seamLock(seam.record).withLock {
            keptSeam(run, part, seam, session)?.let { return@withLock it }
            if (short != null) return@withLock Crossing(regions, short)
            // Before it is kept, so both its pages letter what a spot of it takes from the reading before ([HeldText]).
            // A half a page lettered alone stands, as beside a spot, or the two would be drawn over each other
            fun isHalved(old: PageRegion, atFoot: Boolean): Boolean {
                val (index, pageHeight) = if (atFoot == seam.atFoot) {
                    part.index to part.height
                } else {
                    otherIndex(part, seam) to seam.otherSize.second
                }
                val placed = listOf(Seams.onPage(old, height, line, pageHeight, above = atFoot))
                return readOf(index)?.regions.orEmpty().any {
                    it.lettering.isNotBlank() && Seams.isHalf(it, placed, above = atFoot)
                }
            }
            val kept = heldOver(
                run,
                PageRead(regions, read.read.core),
                seam.index,
                seam.record to seam.legacyRecord,
                part.width to height,
                session,
                beside = read.read.regions,
            ) { old -> !isHalved(old, atFoot = true) && !isHalved(old, atFoot = false) }
            val stamp = run.text.stamp
            val record = PageRecord.encode(kept, part.width, height)
            when (session.writeRecord(run.chapter, run.to, seam.index, seam.record, stamp, run.decision, record)) {
                PageWrite.KEPT -> Crossing(kept.regions)
                PageWrite.NOT_STORED -> Crossing(kept.regions, PageRead(kept.regions, kept.core, cutOff = notStored()))
                PageWrite.SUPERSEDED -> null
            }
        }
    }

    // [read], a page or a seam's band under [index] of [size], its empty spots lettered from its [record] of before,
    // today's key and the one before it. A folder that cannot tell throws: kept without them, those lines would be lost
    private suspend fun heldOver(
        run: Plan.Run,
        read: PageRead,
        index: Int,
        record: Pair<String, String?>,
        size: Pair<Int, Int>,
        session: TranslationStorage.Session,
        beside: List<PageRegion> = read.regions,
        free: (PageRegion) -> Boolean = { true },
    ): PageRead {
        if (!HeldText.isWanted(read.regions)) return read
        val (width, height) = size
        val held = session.heldRecord(run.chapter, run.to, index, record.first, record.second)
            .fold({ PageRecord.decode(it, width, height) }, { null }, { throw unreadable() }) ?: return read
        return HeldText.over(read, held, run.to, width, height, beside, free)
    }

    /** A seam's patch as a page lays it: [Kept] by the other page's draw, else [Drawn] beside its pages in this one. */
    private sealed interface SeamPatch {
        val seam: PageSeam

        class Kept(override val seam: PageSeam, val bytes: ByteArray) : SeamPatch

        /**
         * The band of [part]'s [seam] drawn with its crossing [regions], in the band's own fractions; not [kept] where
         * its read was short of its text, or the finished page would lay it.
         */
        class Drawn(
            val part: MangaPart,
            override val seam: PageSeam,
            val regions: List<PageRegion>,
            val core: BooleanArray,
            val kept: Boolean,
        ) : SeamPatch
    }

    /** [part]'s seams that hold crossing regions among its lettered [regions], each kept or to be drawn. */
    private suspend fun patchesOf(
        run: Plan.Run,
        part: MangaPart,
        regions: List<PageRegion>,
        bands: Map<String, BooleanArray>,
        session: TranslationStorage.Session,
    ): List<SeamPatch> = part.seams.mapNotNull { seam ->
        val crossing = regions.filter { Seams.isAt(it, seam.atFoot) }
        if (crossing.all { it.unread || it.foundEmpty }) return@mapNotNull null
        val drawn = seam.under(run.spellings.keyOf(seam.key, crossing, run.to))
        keptPatch(session, run, drawn)?.let { return@mapNotNull SeamPatch.Kept(drawn, it) }
        val (line, height) = bandOf(part, seam)
        val unkept = bands[seam.record]
        val core = unkept
            ?: session.keptRecord(run, seam.index, seam.record, seam.legacyRecord)
                ?.let { PageRecord.decode(it, part.width, height) }?.core
            // A page's record names its seams' crossing regions only while their records are kept ([read])
            ?: throw IllegalStateException("A seam's read is no longer kept")
        val onBand = run.spellings.spelled(crossing, run.to)
            .map { Seams.onBand(it, height, line, part.height, seam.atFoot) }
        SeamPatch.Drawn(part, drawn, onBand, core, kept = unkept == null)
    }

    // This seam with its patch kept under [key]
    private fun PageSeam.under(key: String) =
        if (key == this.key) this else PageSeam(index, key, record, atFoot, other, otherSize, null, legacyRecord)

    // The band's [drawn] copy kept as its seam's patch, its changed pixels alone, unless another run kept one first,
    // which it takes, so both pages lay one drawing; held encoded until each page lays it, and one not [keeps] only held.
    // False beside one the folder could not take, whose pages are shown but not kept
    private suspend fun keepPatch(
        run: Plan.Run,
        seam: PageSeam,
        drawn: Bitmap,
        band: Raster,
        session: TranslationStorage.Session,
        keeps: Boolean,
    ): Pair<ByteArray, Boolean> {
        val patch = Seams.patch(drawn.pixels(), band)
        drawn.recycle()
        val bitmap = Bitmap.createBitmap(patch, band.width, band.height, Bitmap.Config.ARGB_8888)
        val bytes = encode(bitmap)
        bitmap.recycle()
        if (!keeps) return bytes to true
        return seamLock(seam.key).withLock {
            val kept = keptPatch(session, run, seam)
            if (kept != null) return@withLock kept to true
            val stamp = run.text.stamp
            val write = session.writePage(run.chapter, run.to, seam.index, seam.key, stamp, run.decision, bytes)
            bytes to (write != PageWrite.NOT_STORED)
        }
    }

    // [page] with each of its seams' patches laid over its own rows of the band, by the page as it decoded
    private fun laid(page: Bitmap, patches: List<Pair<PageSeam, ByteArray>>): Bitmap {
        if (patches.isEmpty()) return page
        val canvas = Canvas(page)
        for ((seam, bytes) in patches) {
            val patch = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IllegalStateException("A seam's patch could not be decoded")
            val (src, dst) = Seams.rowsOf(page.width, page.height, patch.height, seam.atFoot)
            canvas.drawBitmap(
                patch,
                Rect(0, src.first, page.width, src.last + 1),
                Rect(0, dst.first, page.width, dst.last + 1),
                null,
            )
            patch.recycle()
        }
        return page
    }

    // A seam's kept patch or a read record under its key, else its key from before, kept anew while [run] is current; null
    // where none is kept, a storage failure where the folder cannot tell, since read anew it would be paid for again
    internal suspend fun keptPatch(
        session: TranslationStorage.Session,
        run: Plan.Run,
        seam: PageSeam,
    ) = session.readPage(
        run.chapter,
        run.to,
        seam.index,
        seam.key,
        seam.legacyKey,
        run.text.stamp,
        run.decision,
    ).fold({ it }, { null }, { throw unreadable() })

    private suspend fun TranslationStorage.Session.keptRecord(run: Plan.Run, index: Int, key: String, legacy: String?) =
        readRecord(run.chapter, run.to, index, key, legacy, run.text.stamp, run.decision)
            .fold({ it }, { null }, { throw unreadable() })

    private fun unreadable() = TranslationFailure("The storage folder could not be read", ErrorCode.STORAGE_FAILED)

    private val unreadablePart = PartRead.Failed(ErrorCode.STORAGE_FAILED)

    private fun notStored() = TranslationFailure("The storage folder could not take a page", ErrorCode.STORAGE_FAILED)

    // [block]'s answer, else [unreadable]'s where the folder could not tell what it keeps, a failure told to [failed]
    private inline fun <T> orUnreadable(failed: (ErrorCode?) -> Unit, unreadable: () -> T, block: () -> T): T = try {
        block()
    } catch (e: TranslationFailure) {
        if (e.code != ErrorCode.STORAGE_FAILED) throw e
        failed(e.code)
        unreadable()
    }

    /**
     * [part]'s read as its kept record holds it, null where it is read anew: none kept, a region left unanswered while
     * its kind was left as drawn (asked again once that kind is ticked, the rest coming back unpaid), or a seam whose
     * record is gone, so a patch is never drawn with no erase marks.
     */
    private suspend fun recordedRead(run: Plan.Run, part: MangaPart, session: TranslationStorage.Session): PageRead? =
        session.keptRecord(run, part.index, part.record, part.legacyRecord)
            ?.let { PageRecord.decode(it, part.width, part.height) }
            ?.takeUnless { read -> read.regions.any { holdsBack(run, it) } }
            ?.takeIf {
                part.seams.all { seam -> session.keptRecord(run, seam.index, seam.record, seam.legacyRecord) != null }
            }

    // Whether [region]'s text was left unanswered even once more alone, so its page is not whole, unless its kind is left
    // as drawn; a kindless one's kind waits for the draw's bubbles, so it still counts
    private fun holdsBack(run: Plan.Run, region: PageRegion) =
        (region.unread || (run.readsWhole && MissedText.isLeftOut(region, run.to))) &&
            region.kind.let { it == null || it in run.kinds }

    /**
     * How [page] ends though it is lettered from what it has: cut off ([PageRead.cutOff]), left with text its reader or
     * the text engine did not answer, null where it is whole.
     */
    private fun shortOf(
        run: Plan.Run,
        page: Answered<MangaPart, PageRead>,
        failed: (ErrorCode?) -> Unit,
    ): (() -> PartResult)? {
        val (read, result) = page.read to page.result
        return when {
            result !is PartResult.Whole -> {
                {
                    if ((result as? PartResult.Partial)?.reason == ChapterTranslationResult.Reason.ENGINE_FAILED) {
                        failed(result.error)
                    }
                    result
                }
            }
            read.cutOff != null -> {
                { PartResult.Failed(failure(read.cutOff, failed)) }
            }
            read.regions.any { holdsBack(run, it) } -> {
                {
                    read.refused?.let { PartResult.Failed(failure(it, failed)) }
                        ?: PartResult.Partial(result.answers, ChapterTranslationResult.Reason.INCOMPLETE)
                }
            }
            else -> null
        }
    }

    // [regions], [read] lettered, of a page short of some answers, each of those left as drawn, and all of them where only
    // sound marks have theirs, which are no translation by themselves
    private fun leftAsDrawn(run: Plan.Run, regions: List<PageRegion>, page: Answered<MangaPart, PageRead>) =
        regions.zip(page.read.regions) { region, own ->
            if (isAnswered(run, own, page) && region.lettering.isNotBlank()) region else region.leftAsDrawn()
        }.let { left -> if (letteredOf(run, left) > 0) left else left.map { it.leftAsDrawn() } }

    private fun PageRegion.leftAsDrawn() = copy(lettering = "", unread = true)

    // Whether [region] of [page] has its English: from the page's reader, or a record of it, else from the text engine
    private fun isAnswered(run: Plan.Run, region: PageRegion, page: Answered<MangaPart, PageRead>) = when {
        run.readsWhole && MissedText.isLeftOut(region, run.to) -> false
        page.result is PartResult.Whole || page.read.recorded || (run.readsWhole && run.rewrite == null) -> true
        else -> !page.result.answers[sentOf(run, region)].isNullOrBlank()
    }

    private fun isAnsweredUnstored(run: Plan.Run, page: Answered<MangaPart, PageRead>) =
        page.result !is PartResult.Whole && page.result.error == ErrorCode.STORAGE_FAILED &&
            page.read.regions.all { sentOf(run, it).isBlank() || isAnswered(run, it, page) }

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    // A stop is how a run ends, never a page's failure
    private inline fun <T> runCatchingUnlessStopped(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: Stopped) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    /**
     * A batch's pages decoded as its pipeline asks for them, each kept only while a seam's band, asked for after them,
     * is still to be cut from it, so a band decodes again only the page beside it outside the batch.
     */
    private inner class Cuts(private val bands: List<Pair<MangaPart, PageSeam>>) {
        private val wanted = bands.flatMap { (part, seam) -> listOf(part.index, otherIndex(part, seam)) }.toSet()
        private val decoded = mutableMapOf<Int, Raster>()
        private var left = bands.size

        suspend fun page(part: MangaPart): Raster = decode(part.read()).also {
            if (part.index in
                wanted
            ) {
                decoded[part.index] = it
            }
        }

        suspend fun band(part: MangaPart, seam: PageSeam): Raster = try {
            val own = decoded[part.index] ?: decode(part.read())
            val other = decoded[otherIndex(part, seam)] ?: decode(seam.other())
            val (above, below) = if (seam.atFoot) own to other else other to own
            // A decoder may round a shrunk page's size apart from its neighbour's: no band joins two widths
            check(above.width == below.width) { "A strip seam's pages decoded at two widths" }
            Seams.band(above, below)
        } finally {
            if (--left == 0) decoded.clear()
        }
    }

    // What a seam's band holds through its batch, and each of its two pages decoded to cut it where the batch lacks it
    // ([Cuts.band]), as a band read again has no page of its own in its batch
    private fun bandPixels(part: MangaPart, seam: PageSeam, batch: Set<Int>): Long =
        part.width.toLong() * bandOf(part, seam).second +
            (if (part.index in batch) 0 else part.width.toLong() * part.height) +
            if (otherIndex(part, seam) in batch) 0 else seam.otherSize.first.toLong() * seam.otherSize.second

    // A seam's record and patch kept once though both its pages, in two runs, come to them at once: held only to keep
    // or take what is kept, never over a read or a draw; a fixed set shared by hash, so a long session keeps no lock
    // per seam it ever met. Never taken while another is held
    private fun seamLock(key: String) = seamLocks[Math.floorMod(key.hashCode(), SEAM_LOCKS)]

    private val seamLocks = Array(SEAM_LOCKS) { Mutex() }

    // The seam bands runs are reading now, by chapter, target and record, each until its run has kept it or given up
    private val readingSeams = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    /**
     * [count] images [page] gives, of [pixels] each, read as [run]'s pages are; one whose detection [asks] says to leave
     * reads as its detected text alone, with no request ([Seams.hasText]). One whose [needs] all failed is asked nothing.
     */
    private suspend fun readRasters(
        run: Plan.Run,
        count: Int,
        pixels: (Int) -> Long,
        page: suspend (Int) -> Raster,
        session: TranslationStorage.Session,
        gate: SpendGate,
        due: PhoneLock.Due,
        asked: MutableMap<String, ImageAnswers.Came>,
        failed: (ErrorCode?) -> Unit,
        asks: (Int, Detection) -> Boolean = { _, _ -> true },
        needs: (Int) -> List<Int> = { emptyList() },
    ): List<PartRead<PageRead>> {
        val answers = run.reader?.let { engine ->
            ImageAnswers(
                session,
                run.chapter,
                run.to,
                run.text.stamp,
                run.readKey,
                run.legacyReadKey,
                paid,
                { answeredUnder(engine, run.readerKey.orEmpty()) },
                gate.unstored,
                asked,
            ) {
                Spending.mayAskAgain(engine)
            }
        }
        val reader = answers?.let { (run.reader as? ReadsImages)?.let { engine -> GatedImages(engine, gate, it) } }
        val fileOf = models::fileOf
        val pipeline = pipeline(run)
        val ends = { e: Exception -> codeOf(e) in TranslationRun.FATAL }
        val detecting = { session: (PageModel) -> OrtSession -> TextDetector.detecting(session, run.findText) }
        val reads = when {
            reader == null ->
                pipeline.readOnPhone({ FreePageReader.open(it, fileOf, run.findText) }, count, pixels, page, due, ends)
            run.led -> {
                val led = LedPageReader(reader, run.checks)
                pipeline.read(led, detecting, count, pixels, page, due, asks, needs, ends)
            }
            else -> {
                val target = AiContract.languageName(run.to)
                val raw = run.mode == PageMode.RAW
                val checks = run.checks && raw
                val names = PageNames(if (raw) run.text.terms else emptyList())
                val learn: (suspend (List<LearnedName>, List<String>) -> Unit)? = if (run.learnNames) {
                    { found, texts ->
                        glossary.learnFound(run.text.chapter.series, run.text.terms, found, texts.size, run.to) {
                            PageNames.isLearnable(it, texts)
                        }
                    }
                } else {
                    null
                }
                val vision =
                    VisionPageReader(
                        reader,
                        run.mode,
                        run.from,
                        target,
                        run.to,
                        checks,
                        names,
                        learn,
                        run.instructions,
                    )
                pipeline.read(vision, detecting, count, pixels, page, due, asks, needs, ends)
            }
        }
        val ended = ErrorCode.STORAGE_FAILED.takeIf { answers?.unstored == true }
        return reads.map { read ->
            read.fold(
                { PartRead.Ok(if (run.mode == PageMode.OVERLAID) respelled(it, run) else it, ended) },
                { PartRead.Failed(failure(it, failed)) },
            )
        }
    }

    // Every page is lettered with what it has. One whose text is answered whole is kept; one short of some ([shortOf]) is
    // for [shownUnfinished] and kept as unfinished, and ends as what it is short of ends it: only a page held whole
    // stays over it, and nothing is drawn. One the folder could not take a file of is shown the same way, whatever is
    // held, as it was paid for
    internal suspend fun draw(
        run: Plan.Run,
        answered: List<Answered<MangaPart, PageRead>>,
        session: TranslationStorage.Session,
        gate: SpendGate,
        shown: (Int, ByteArray) -> Unit,
        shownUnfinished: (Int, ByteArray) -> Unit = shown,
        // Beside [shownUnfinished], a page no file holds
        unkept: (MangaPart, ByteArray) -> Unit = { _, _ -> },
        reported: (ErrorCode?) -> Unit,
    ): List<PartResult> = withIOContext {
        // Answered whole, though nothing could store the answers: made as any whole page, then ended for it
        val pages = answered.mapTo(mutableListOf()) {
            if (!isAnsweredUnstored(run, it)) return@mapTo it
            Answered(
                it.part,
                it.read,
                PartResult.Whole(it.result.answers, run.text.engine.name),
                ErrorCode.STORAGE_FAILED,
            )
        }
        // A free redraw for a caller who agreed to pay nothing that fails leaves the chapter offering Translate, which
        // tries again, rather than showing a failure nobody asked to see
        val failed: (ErrorCode?) -> Unit = if (gate.keptOnly) { _ -> } else reported
        val results = arrayOfNulls<PartResult>(pages.size)
        val unstored = { PartResult.Failed(failure(notStored(), failed)) }
        val lettered = answered.indices.mapNotNull { i ->
            val page = pages[i]
            val result = page.result
            val short = shortOf(run, page, failed)
            val regions = lettering(run, page.read.regions, result.answers)
                .let { if (short == null) it else leftAsDrawn(run, it, page) }
            if ((result as? PartResult.Partial)?.reason in ENDED ||
                (short != null && staysOver(run, page, regions, session))
            ) {
                results[i] = if (page.ends == ErrorCode.STORAGE_FAILED) unstored() else short?.invoke() ?: result
                return@mapNotNull null
            }
            if (short != null) return@mapNotNull i to regions
            val part = page.part
            val (own, record) = page.read to (part.record to part.legacyRecord)
            val read = PageRead(regions, own.core, own.recorded, own.cutOff, own.bands, own.refused)
            val filled = try {
                heldOver(run, read, part.index, record, part.width to part.height, session) { line ->
                    // One its seam stands in for would be recorded, drawn by neither and out of the menu's count
                    line in Seams.own(regions + line, part.seams.map { it.atFoot })
                }
            } catch (e: TranslationFailure) {
                results[i] = PartResult.Failed(failure(e, failed))
                return@mapNotNull null
            }
            pages[i] = Answered(part, filled, result, page.ends)
            i to filled.regions
        }
        val keys = lettered.associate { (i, regions) -> i to run.spellings.keyOf(pages[i].part.key, regions, run.to) }
        suspend fun keep(i: Int, bytes: ByteArray): PartResult {
            val page = pages[i]
            val key = keys.getValue(i)
            // Not kept, the page is not done, so the chapter is not finished by it
            when (
                session.writePage(
                    run.chapter,
                    run.to,
                    page.part.index,
                    key,
                    run.text.stamp,
                    run.decision,
                    bytes,
                )
            ) {
                PageWrite.KEPT -> Unit
                // A later plan, Clear translations, Translate again or Delete translation ended the run
                PageWrite.SUPERSEDED ->
                    return PartResult.Partial(page.result.answers, ChapterTranslationResult.Reason.SETTINGS_CHANGED)
                PageWrite.NOT_STORED -> {
                    if (!PageMarks.isAsItWas(bytes)) {
                        unkept(page.part, bytes)
                        shownUnfinished(page.part.index, bytes)
                    }
                    return unstored()
                }
            }
            shown(page.part.index, bytes)
            // A page whose text the text engine translated names the engines that answered it, its backup included
            val engine = (page.result as? PartResult.Whole)?.engine?.takeIf { !run.readsWhole } ?: run.engine
            return PartResult.Whole(page.result.answers, engine)
        }

        // Shown though the folder could not take it, as nothing counts on its being there
        suspend fun keepUnfinished(i: Int, short: () -> PartResult, page: ByteArray): PartResult {
            val part = pages[i].part
            val bytes = page + PageMarks.lettered(letteredOf(run, lettered.first { it.first == i }.second))
            val (stamp, decision) = run.text.stamp to run.decision
            val write =
                session.writeUnfinishedPage(run.chapter, run.to, part.index, part.key, stamp, decision, bytes)
            if (write == PageWrite.SUPERSEDED) {
                return PartResult.Partial(
                    pages[i].result.answers,
                    ChapterTranslationResult.Reason.SETTINGS_CHANGED,
                )
            }
            if (write == PageWrite.NOT_STORED) unkept(part, bytes)
            shownUnfinished(part.index, bytes)
            return if (write == PageWrite.NOT_STORED) unstored() else short()
        }
        // Before the draw, so a page whose draw fails or is stopped is drawn again from its read, not read again. A page
        // whose record the folder could not take is shown but not kept: kept without it, a chapter given Translate again would
        // end its mark with the old record under the key, and the next draw change would draw the old translation
        val shorts = lettered.associate { (i, regions) ->
            val page = pages[i]
            val short = shortOf(run, page, failed)
            // One whose answers nothing could store is recorded all the same, so Retry draws it asking none of them
            val ends = page.ends == ErrorCode.STORAGE_FAILED
            if (page.read.recorded || short != null) return@associate i to if (ends) unstored else short
            val record = PageRecord.encode(PageRead(regions, page.read.core), page.part.width, page.part.height)
            val write = session.writeRecord(
                run.chapter,
                run.to,
                page.part.index,
                page.part.record,
                run.text.stamp,
                run.decision,
                record,
            )
            i to if (write == PageWrite.NOT_STORED || ends) unstored else null
        }
        val (drawing, blank) = lettered.partition { (_, regions) -> regions.any { it.lettering.isNotBlank() } }
        // A page nothing was answered on holds text still, so it is not kept as left as it was
        blank.forEach { (i, regions) ->
            results[i] = shorts[i]?.invoke() ?: keep(i, PageMarks.spots(spotsOf(run, regions)))
        }
        val carried = drawing.flatMap { (_, regions) -> regions.filter { it.carried }.map { it.lettering } }.toSet()
        if (drawing.isEmpty()) return@withIOContext results.map { it!! }
        val spelled = drawing.associate { (i, regions) -> i to run.spellings.spelled(regions, run.to) }
        val respells = !run.spellings.isEmpty
        // The pages held whole already, each as it is held, which a page read before only draws in another spelling
        val redrawn = drawing.map { it.first }.filter { pages[it].read.recorded }.mapNotNull { i ->
            val part = pages[i].part
            val held = otherSpelling(run, part, session) ?: plainAt(run, part, session).takeIf { respells }
            held?.first?.fold({ it }, { null }, { null })?.let { i to it }
        }.toMap()

        // Those of [cramped] that would be worse laid on page [i] than on the one held. An engine that shortens nothing
        // left the lines no spelling changed as cramped there
        fun isWorse(i: Int, regions: List<PageRegion>, cramped: Set<String>, shorter: SpelledLines?) =
            shorter?.isUnanswered(cramped) ?: spelled.getValue(i).zip(regions)
                .any { (drawn, own) -> drawn.lettering in cramped && drawn.lettering != own.lettering }

        fun linesOf(pages: Collection<Int>) = pages.flatMap { spelled.getValue(it) }.mapTo(HashSet()) { it.lettering }
        val shorter = shorter(run, session, gate, carried)?.let { asked ->
            SpelledLines(
                asked,
                checkNotNull(shorter(run, session, SpendGate(gate.isOpen, keptOnly = true) { false }, carried)),
                if (respells) {
                    drawing.flatMap { (i, regions) ->
                        spelled.getValue(i).zip(regions) { drawn, own -> drawn.lettering to own }
                    }.toMap()
                } else {
                    emptyMap()
                },
                linesOf(redrawn.keys) - linesOf(spelled.keys - redrawn.keys),
                run.spellings,
                run.to,
            )
        }

        try {
            // Each page's seam patches: kept, or their bands drawn in this draw beside the pages, so the detector and
            // LaMa load once for the batch; a seam that fails fails its pages
            val patches = drawing.associate { (i, regions) ->
                i to runCatchingUnlessStopped { patchesOf(run, pages[i].part, regions, pages[i].read.bands, session) }
            }
            val drawn = drawing.filter { (i, _) ->
                patches.getValue(i).onFailure { results[i] = PartResult.Failed(failure(it, failed)) }.isSuccess
            }
            val bands = drawn.flatMap { (i, _) -> patches.getValue(i).getOrThrow() }
                .filterIsInstance<SeamPatch.Drawn>()
                .distinctBy { it.seam.key }
            val cuts = Cuts(bands.map { it.part to it.seam })
            val cut = arrayOfNulls<Raster>(bands.size)
            val drawings = drawn.map { (i, _) ->
                val part = pages[i].part
                val read = pages[i].read
                // A page read again soon asks no line shorter: its English may change, or nothing can be kept
                PagePipeline.Drawing(
                    { cuts.page(part) },
                    Seams.own(spelled.getValue(i), part.seams.map { it.atFoot }),
                    read.core,
                    shortens = shorts[i] == null,
                )
            } + bands.mapIndexed { k, band ->
                // A patch letters its crossing English as answered, never asked shorter: a line still to be asked would
                // hold back both its pages for a band neither of them is
                PagePipeline.Drawing(
                    { cuts.band(band.part, band.seam).also { cut[k] = it } },
                    band.regions,
                    band.core,
                    shortens = false,
                )
            }
            val bytes = drawBytes(drawnSizes(drawn.map { (i, _) -> pages[i].part }, bands.map { it.part to it.seam }))
            if (drawings.isNotEmpty()) {
                val out = pipeline(run).draw(gate.isOpen, drawings, bytes, shorter?.let { it::of })
                val kept = bands.mapIndexed { k, band ->
                    band.seam.key to out[drawn.size + k].fold(
                        {
                            runCatchingUnlessStopped {
                                keepPatch(run, band.seam, it.bitmap, cut[k]!!, session, band.kept)
                            }
                        },
                        { Result.failure(it) },
                    )
                }.toMap()

                // How a page with a line still to be asked shorter ends, though it is lettered; null where it has none
                fun crampedOn(i: Int, lines: Set<String>): (() -> PartResult)? {
                    val left = shorter?.missing(lines)?.takeIf { it.isNotEmpty() } ?: return null
                    val why = left.values.firstNotNullOfOrNull { it }
                    return {
                        why?.let { PartResult.Failed(failure(it, failed), ofText = true) } ?: PartResult.Partial(
                            pages[i].result.answers,
                            ChapterTranslationResult.Reason.NOT_ASKED,
                        )
                    }
                }
                drawn.forEachIndexed { k, (i, regions) ->
                    val laying = patches.getValue(i).getOrThrow().map { patch ->
                        patch.seam to when (patch) {
                            is SeamPatch.Kept -> Result.success(patch.bytes to true)
                            is SeamPatch.Drawn -> kept.getValue(patch.seam.key)
                        }
                    }
                    val page = out[k]
                    val seamFailure = laying.firstNotNullOfOrNull { it.second.exceptionOrNull() }
                    results[i] = when {
                        page.isFailure -> PartResult.Failed(failure(page.exceptionOrNull()!!, failed))
                        seamFailure != null -> {
                            page.getOrThrow().bitmap.recycle()
                            PartResult.Failed(failure(seamFailure, failed))
                        }
                        else -> {
                            val (bitmap, cramped) = page.getOrThrow().let { it.bitmap to it.cramped }
                            val patched = laying.map { it.first to it.second.getOrThrow() }
                            val bytes = try {
                                encode(laid(bitmap, patched.map { it.first to it.second.first }))
                            } finally {
                                bitmap.recycle()
                            }
                            val short = shorts[i] ?: unstored.takeIf { patched.any { !it.second.second } }
                            val small = if (short == null) crampedOn(i, cramped) else null
                            val held = redrawn[i]?.takeIf { short == null && isWorse(i, regions, cramped, shorter) }
                            when {
                                // Its shorter English no longer kept, a line would be cramped that fits on the page
                                // held, so that page stands in for this spelling
                                held != null -> keep(i, held)
                                // Known short only now it is drawn, so what [staysOver] it is asked again
                                small != null && staysOver(run, pages[i], regions, session) -> small()
                                else -> (short ?: small)?.let { keepUnfinished(i, it, bytes) }
                                    ?: keep(i, bytes + PageMarks.spots(spotsOf(run, regions)))
                            }
                        }
                    }
                }
            }
        } catch (_: Stopped) {
            // What was kept stays, the rest is tried again when asked
            drawing.forEach { (i, _) ->
                results[i] = PartResult.Partial(pages[i].result.answers, ChapterTranslationResult.Reason.STOPPED)
            }
        }
        // One only drawn in another spelling was answered by whom the page held was, a backup perhaps
        redrawn.keys.forEach { i ->
            val by = pages[i].part.answeredBy(pages[i].part.key) ?: return@forEach
            (results[i] as? PartResult.Whole)?.let { results[i] = PartResult.Whole(it.answers, by) }
        }
        // A page kept with a shorter line nothing could store is whole, but nothing more is to be asked after it
        results.map { it!! }.map {
            if (shorter?.unstored != true || it !is PartResult.Whole) return@map it
            failed(ErrorCode.STORAGE_FAILED)
            PartResult.Partial(
                it.answers,
                ChapterTranslationResult.Reason.ENGINE_FAILED,
                ErrorCode.STORAGE_FAILED,
            )
        }
    }

    // Whether [page], short of some answers and lettered as [regions], is left behind the page held whole before Translate
    // again, or an unfinished one lettering more. One left as it was held no text to lose, a folder that cannot tell hides
    // no page paid for, nor does one that could not be stored
    private suspend fun staysOver(
        run: Plan.Run,
        page: Answered<MangaPart, PageRead>,
        regions: List<PageRegion>,
        session: TranslationStorage.Session,
    ): Boolean {
        val whole = page.result is PartResult.Whole && page.read.regions.none { holdsBack(run, it) }
        if (whole && page.read.cutOff?.code == ErrorCode.STORAGE_FAILED) return false
        val part = page.part
        return whole(run, part, session)
            .fold({ !PageMarks.isAsItWas(it) }, { false }, { false }) ||
            previous(run, part, session).fold({
                PageMarks.letteredOn(it) > letteredOf(run, regions)
            }, { false }, { false })
    }

    // How many of [regions] have their English, sound marks read as their punctuation aside, as many as a byte holds
    private fun letteredOf(run: Plan.Run, regions: List<PageRegion>) =
        regions.count { HeldText.hasEnglish(it, run.to) }.coerceAtMost(Byte.MAX_VALUE.toInt())

    // How many spots a page of [regions] leaves as drawn, of the kinds [run] letters
    private fun spotsOf(run: Plan.Run, regions: List<PageRegion>) =
        Seams.spots(regions.filter { region -> region.kind.let { it == null || it in run.kinds } })

    // Each region in its answer, keyed by what was sent: the original read, or a cleaned page's lettering rewritten. One of
    // sound marks its engine answered in no words is lettered as its punctuation
    private fun lettering(run: Plan.Run, regions: List<PageRegion>, answers: Map<String, String>) = regions.map {
        val lettering = answers[sentOf(run, it)]?.takeIf(String::isNotBlank) ?: it.lettering
        val marks = SoundMarks.answerTo(it.original, run.to)
            ?.takeIf { lettering.isBlank() || SoundMarks.answerTo(lettering, run.to) != null }
        it.copy(lettering = marks ?: lettering)
    }

    private fun sentOf(run: Plan.Run, region: PageRegion) = if (run.readsWhole) region.lettering else region.original

    private fun shorter(run: Plan.Run, session: TranslationStorage.Session, gate: SpendGate, carried: Set<String>) =
        run.shortens?.let { ShorterLines(it, run.to, session, gate, paid, run.chapter, run.text.stamp, carried) }

    private suspend fun pipeline(run: Plan.Run): PagePipeline {
        val lettering = painter(run.font) { LetterPainter.bundled(context.assets) }
        return PagePipeline(
            models::fileOf,
            lettering,
            painter(run.drawnFont) { LetterPainter.bundledDrawn(context.assets) },
            raw = run.mode == PageMode.RAW,
            run.kinds,
            phone,
            shares,
            run.captionFont.takeIf { it.isNotBlank() }?.let { painter(it) { lettering } } ?: lettering,
            run.eraseGrow,
        )
    }

    private fun codeOf(e: Throwable) = (e as? TranslationFailure)?.code

    private fun failure(e: Throwable, failed: (ErrorCode?) -> Unit): ErrorCode? {
        logTranslationFailure(e) { "Page translation failed" }
        return codeOf(e).also(failed)
    }

    private fun respelled(read: PageRead, run: Plan.Run): PageRead {
        val spaced = TranslationSegments.isSpaced(run.to)
        return PageRead(
            read.regions.map { it.copy(lettering = GlossarySwap.respell(it.lettering, run.names, spaced)) },
            read.core,
            cutOff = read.cutOff,
            refused = read.refused,
        )
    }

    // Any font the novel reader offers, resolved as it resolves them; one that has gone letters in [bundled]
    private suspend fun painter(font: String, bundled: () -> LetterPainter): LetterPainter {
        val face = when (val source = readerFontSource(font)) {
            ReaderFontSource.SourceDefault -> null
            is ReaderFontSource.Generic -> source.family.typeface
            is ReaderFontSource.UserFile -> {
                fonts.warm(source.fileName)
                fonts.typeface(source.fileName)
            }
            is ReaderFontSource.Bundled -> withIOContext {
                runCatching { Typeface.createFromAsset(context.assets, source.assetPath) }.getOrNull()
            }
        }
        return face?.let(::LetterPainter) ?: bundled()
    }

    private fun decode(bytes: ByteArray): Raster {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = sampleOf(bounds.outWidth, bounds.outHeight)
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: error("A page image could not be decoded")
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        bitmap.recycle()
        return Raster(width, height, pixels)
    }

    private fun encode(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use { out ->
        val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        bitmap.compress(format, QUALITY, out)
        out.toByteArray()
    }

    companion object {
        /** Raised when a change to reading a page must reach the pages already kept: every one is read and drawn again. */
        const val READ_VERSION = 10

        // Ends of a run whose text is not to be shown: nobody wants it, or it answers to settings since changed
        private val ENDED =
            setOf(ChapterTranslationResult.Reason.STOPPED, ChapterTranslationResult.Reason.SETTINGS_CHANGED)

        /**
         * Raised when a change to the erase, fill or lettering changes the pixels drawn, so every kept page is drawn
         * again from its read record, asking nothing again but a cramped line's shorter English ([ShorterLines]).
         */
        const val DRAW_VERSION = 21

        /**
         * What decides a page's read under [readVersion] and [translatedBy], and what decides its pixels: that, the
         * [drawVersion], the [font], the [drawnFont] drawn lettering's English is set in, the [kinds] lettered and the
         * [captionFont] and [eraseGrow]. Every kind lettered, the bundled drawn font, no caption font and the erase's own
         * growth add nothing, so a page's key reads as it did before any of them could be chosen.
         */
        internal fun decisions(
            readVersion: Int,
            drawVersion: Int,
            font: String,
            drawnFont: String,
            kinds: Set<RegionKind>,
            translatedBy: List<String>,
            captionFont: String = "",
            eraseGrow: Double = 1.0,
        ) = (listOf(READ_VERSION_MARK + readVersion) + translatedBy).joinToString("\u0000").let { read ->
            val left = RegionKind.entries.filter { it !in kinds }
            val drawn = listOf(read, DRAW_VERSION_MARK + drawVersion, font) +
                listOfNotNull(
                    drawnFont.takeIf { it.isNotBlank() }?.let { DRAWN_FONT_MARK + it },
                    captionFont.takeIf { it.isNotBlank() }?.let { CAPTION_FONT_MARK + it },
                    eraseGrow.takeIf { it != 1.0 }?.let { ERASE_GROW_MARK + it },
                    left.takeIf { it.isNotEmpty() }?.joinToString(",", prefix = LEFT_OUT_MARK),
                )
            read to drawn.joinToString("\u0000")
        }

        /**
         * Page [index], [page], as a part made under [decision] and [readDecision], with a seam to each of the slices
         * [above] and [below] it that it joins ([Seams.joins]); both pages of a seam name it alike.
         */
        internal fun partOf(
            decision: String,
            readDecision: String,
            index: Int,
            page: Slice,
            above: Slice?,
            below: Slice?,
        ): MangaPart {
            fun seam(other: Slice, atFoot: Boolean): PageSeam? {
                val (top, bottom) = if (atFoot) page to other else other to page
                if (!Seams.joins(top.size, bottom.size)) return null
                val both = "${top.hash}:${bottom.hash}"
                val at = Seams.index(if (atFoot) index else index - 1)
                return PageSeam(at, keyOf(both, decision), keyOf(both, readDecision), atFoot, other.read, other.size)
            }
            val seams = listOfNotNull(above?.let { seam(it, false) }, below?.let { seam(it, true) })
            // A page's seams decide its read and its pixels too, so a neighbour that changes reads and draws it again
            val joined = seams.joinToString("") { "\u0000" + it.record }
            val (width, height) = page.size
            return MangaPart(
                index,
                page.hash,
                keyOf(page.hash, decision + joined),
                keyOf(page.hash, readDecision + joined),
                width,
                height,
                seams,
                read = page.read,
            )
        }

        /** [partOf] under [run]'s decisions, with the keys its files were kept under before those. */
        internal fun partUnder(run: Plan.Run, index: Int, page: Slice, above: Slice?, below: Slice?) =
            partOf(run.decision, run.readDecision, index, page, above, below).withKeptAs(
                run.legacyDecision?.let { partOf(it, run.legacyReadDecision ?: it, index, page, above, below) },
                run.goneDecisions.map { (drawn, read) -> partOf(drawn, read, index, page, above, below) },
            )

        /** A page's file, or its read record, named by its image's [hash] and what decided it. */
        internal fun keyOf(hash: String, decision: String) =
            Hash.sha256(hash + "\u0000" + decision).take(KEY_LENGTH)

        /**
         * What a page's units are, after the translate prompt: the free and led readers send them to the text engine,
         * and the prompt's hash is in a page's read decision, so a change here reads their kept pages again.
         */
        internal const val PAGE_LETTERING = """

The texts are the lettering of one manga page, one text for each speech bubble, caption, sign or sound effect, in reading order. They were read from the image by machine, so a character may be misread: translate what was most likely written.
- Dialogue: natural spoken {TARGET_LANG} in the speaker's voice, about as long as the original, since it is lettered back into the same bubble
- Sound effects and interjections: a short {TARGET_LANG} sound effect or interjection, never a description of the sound
- Credits, titles and notes: translated plainly as written
- A sentence can run across several texts, and on from the page before: translate each text as its own part of it, in the same order"""

        // So no key matches one from before reads and draws were versioned apart
        private const val READ_VERSION_MARK = "read "
        private const val DRAW_VERSION_MARK = "draw "
        private const val LEFT_OUT_MARK = "left "
        private const val DRAWN_FONT_MARK = "drawn font "
        private const val CAPTION_FONT_MARK = "caption font "
        private const val ERASE_GROW_MARK = "erase grow "

        /** Every role a manga chapter may use; which of them one does is known only once its series is planned. */
        val ROLES = EngineRole.entries.toSet()

        private const val JAPANESE = "ja"

        // In a led reader's page key, so its pages are never taken for the same engine's whole-page reads
        private const val LED = "led"
        private const val IMPROVED = "improved"

        /**
         * How many times smaller a page [width] by [height] is decoded, a power of two: within [MAX_WIDTH] across, so a
         * long strip keeps its width, [MAX_PIXELS] in all, so a page that only claims to be huge is not decoded whole,
         * and drawn alone within the [heap] ([drawFits]).
         */
        internal fun sampleOf(width: Int, height: Int, heap: Long = Runtime.getRuntime().maxMemory()): Int {
            var sample = 1
            while (width / sample > MAX_WIDTH ||
                width.toLong() * height / (sample.toLong() * sample) > MAX_PIXELS ||
                // A heap no larger than what the app holds bounds nothing, rather than shrinking a page to nothing
                (heap > RESERVE && !drawFits(listOf(width / sample to height / sample), heap))
            ) {
                sample *= 2
            }
            return sample
        }

        /**
         * Whether pages decoded at [sizes] may be drawn as one batch in [heap]: at most [BATCH], each holding
         * [HELD_BYTES] a pixel until the batch ends, and the largest tile worked at [WORK_BYTES] a pixel more. Measured
         * on a Galaxy A22: a 16 MP page drawn whole needed at least 35 bytes a pixel, and four 1.4 MP pages 149 MB.
         */
        internal fun drawFits(sizes: List<Pair<Int, Int>>, heap: Long = Runtime.getRuntime().maxMemory()): Boolean =
            fits(sizes.size, sizes, heap)

        /**
         * Whether [parts] may be drawn as one batch in [heap], as [drawFits] judges pages, with every seam band of theirs
         * a draw may lay beside them: which bands it draws is known only once the pages are read.
         */
        internal fun drawsTogether(parts: List<MangaPart>, heap: Long = Runtime.getRuntime().maxMemory()): Boolean =
            fits(parts.size, drawnSizes(parts), heap)

        private fun fits(pages: Int, sizes: List<Pair<Int, Int>>, heap: Long) =
            pages <= BATCH && drawBytes(sizes) <= heap - RESERVE

        /**
         * What a draw of [parts] holds at once, as [drawBytes] counts it: the pages, each of [bands] drawn as a page
         * beside them, and the largest page beside the batch decoded only to cut one, as bands are cut one at a time.
         */
        internal fun drawnSizes(
            parts: List<MangaPart>,
            bands: List<Pair<MangaPart, PageSeam>> =
                parts.flatMap { part -> part.seams.map { part to it } }.distinctBy { (_, seam) -> seam.key },
        ): List<Pair<Int, Int>> {
            val batch = parts.map { it.index }.toSet()
            val beside = bands.filter { (part, seam) -> otherIndex(part, seam) !in batch }.map { it.second.otherSize }
            return parts.map { it.width to it.height } +
                bands.map { (part, seam) -> part.width to bandOf(part, seam).second } +
                listOfNotNull(beside.maxByOrNull { (w, h) -> w.toLong() * h })
        }

        // [part]'s [seam]'s line and its band's height, by the two pages' sizes, decoding neither
        internal fun bandOf(part: MangaPart, seam: PageSeam): Pair<Int, Int> {
            val (aboveHeight, belowHeight) = if (seam.atFoot) {
                part.height to seam.otherSize.second
            } else {
                seam.otherSize.second to part.height
            }
            val line = Seams.aboveRows(part.width, aboveHeight).count()
            return line to line + Seams.belowRows(part.width, belowHeight).count()
        }

        // The page beside [part] across [seam]
        internal fun otherIndex(part: MangaPart, seam: PageSeam) = if (seam.atFoot) part.index + 1 else part.index - 1

        /** What a draw of pages decoded at [sizes] holds of the heap, as [drawFits] counts it. */
        internal fun drawBytes(sizes: List<Pair<Int, Int>>): Long {
            val held = sizes.sumOf { (w, h) -> HELD_BYTES * w * h }
            val working = sizes.maxOf { (w, h) ->
                WORK_BYTES * minOf(w.toLong() * h, (StripTiles.TALL * w * w).toLong())
            }
            return held + working
        }

        // Pages a draw takes at most, so the reader shows its first pages soon
        private const val BATCH = 4

        private const val MAX_WIDTH = 1600
        private const val MAX_PIXELS = 16_000_000L

        // A page's pixels, its erase marks and its filled copy, kept until its batch is lettered
        private const val HELD_BYTES = 14L

        // The erase and fill's own arrays for the tile in hand, over what it holds
        private const val WORK_BYTES = 26L

        // What the rest of the app holds, a reader open included
        private const val RESERVE = 128L * 1024 * 1024

        private const val KEY_LENGTH = 16
        private const val QUALITY = 90

        private const val SEAM_LOCKS = 64
    }
}

/**
 * [MangaPageTranslator.plan], and where nothing can translate the chapter now (no engine or page reader set up, or one
 * that cannot take its language or is still fetching a model) why, beside a plan reading only what is kept, so one
 * translated before is still shown.
 */
suspend fun MangaPageTranslator.planOrKept(
    manga: Manga,
    chapter: Chapter,
): Pair<MangaPageTranslator.Plan, TranslationStatus?> {
    val plan = plan(manga, chapter)
    // One that failed could not read the chapter's folder, so what is kept there cannot be told
    val why = ((plan as? MangaPageTranslator.Plan.Skip)?.status as? TranslationStatus.Original)
        ?.takeIf { it.reason != TranslationStatus.Reason.ENGINE_FAILED } ?: return plan to null
    val kept = plan(manga, chapter, keptOnly = true) as? MangaPageTranslator.Plan.Run ?: return plan to null
    return kept to why
}

// The user's own terms a job swaps or keeps, as the part of a page's key an edit to them misses by
private val ChapterJobSpec.usersTerms get() = GlossarySwap.encoded(terms.filter { it.isUsers })

/** Where [chapter]'s translated pages are kept and which job is theirs. */
fun translatedChapter(manga: Manga, chapter: Chapter) =
    TranslatedSeries.manga(manga.id, manga.source, manga.url).chapter(chapter.id, chapter.name, chapter.url)
