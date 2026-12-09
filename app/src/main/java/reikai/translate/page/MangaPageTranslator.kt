package reikai.translate.page

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.source.SourceKey
import reikai.domain.translate.GlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.ImproveEnglish
import reikai.domain.translate.TranslationPreferences
import reikai.domain.translate.TranslationPrompt
import reikai.domain.translate.TranslationSwitch
import reikai.novel.font.NovelFontManager
import reikai.translate.AskedChapters
import reikai.translate.ChapterJobSpec
import reikai.translate.ChapterNameTranslation
import reikai.translate.ChapterTranslationService
import reikai.translate.GlossarySwap
import reikai.translate.SeriesTranslationSettings
import reikai.translate.Stopped
import reikai.translate.TitleTranslator
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationCaller
import reikai.translate.TranslationFolder
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationSegments
import reikai.translate.TranslationStatus
import reikai.translate.TranslationStorage
import reikai.translate.engine.AiEngine
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationEngines
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.page.free.FreePageReader
import reikai.translate.page.image.Raster
import reikai.translate.page.letter.LetterPainter
import reikai.translate.page.model.PageModels
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayOutputStream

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
    private val titles: TitleTranslator,
    private val pageText: PageTextTranslation,
    private val folder: TranslationFolder,
    private val models: PageModels,
    private val preferences: TranslationPreferences,
    private val fonts: NovelFontManager,
    private val engines: TranslationEngines,
    private val storage: TranslationStorage,
    private val names: ChapterNameTranslation,
    private val glossary: GlossaryRepository,
) {

    sealed interface Plan {
        /** Not translated, and why. */
        data class Skip(val status: TranslationStatus) : Plan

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
            val reader: TranslationEngine? = null,
            /** What decides the reader's answers beyond the image and the question ([ImageAnswers]). */
            val readKey: String = "",
            /** Whether [reader] is led by the phone's detector and only transcribes, for the text engine to translate. */
            val led: Boolean = false,
            /** Whether reading the pages may charge, when only a chapter asked for is read ([AskedChapters]). */
            val paid: Boolean = false,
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
            /** The language the reader line names: [from], or auto when a whole-page reader read whatever was there. */
            val shownFrom: String = from,
        ) : Plan
    }

    /** What translating [chapter] of [manga] would do, or why it is not translated. */
    suspend fun plan(manga: Manga, chapter: Chapter): Plan {
        val global = planning.global()
        if (!global.isOn || !TranslationSwitch.translates(manga.viewerFlags, global.translateMangaPages)) {
            return Plan.Skip(TranslationStatus.Off)
        }
        val selected =
            global.engine ?: return Plan.Skip(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        val series = EntryId.Manga(manga.id)
        val from = titles.languageOf(SourceKey.Manga(manga.source), series)
        val to = planning.target()
        // A scanlation in the reading language is only cleaned of its leftover original text, and only for a series
        // switched on by hand, never by the manga default, since most have nothing to clean and each page may cost
        val cleans = ChapterTranslationService.sameLanguage(from, to)
        if (cleans && TranslationSwitch.ofFlags(manga.viewerFlags) != true) return Plan.Skip(TranslationStatus.Off)
        if (cleans && preferences.pageReader().get() == TranslationPreferences.PAGE_READER_PHONE) {
            return Plan.Skip(TranslationStatus.Off)
        }
        val reader = engines.pageReader()
        if (reader == null && preferences.pageReader().get() != TranslationPreferences.PAGE_READER_PHONE) {
            return Plan.Skip(TranslationStatus.Original(TranslationStatus.Reason.NO_ENGINE))
        }
        // Led by the phone's detector, the engine only transcribes, and the text engine translates
        val led = reader != null && when (preferences.pageBubbles().get()) {
            TranslationPreferences.BUBBLES_MODEL -> false
            TranslationPreferences.BUBBLES_PHONE -> true
            else -> (reader as ReadsImages).runsLocally
        }
        // Only an engine finding the bubbles itself reads any language, and translates it as it reads; cleaning needs
        // one, since it reads the English already lettered there
        val readsWhole = reader != null && !led
        if (cleans && !readsWhole) return Plan.Skip(TranslationStatus.Off)
        if (!readsWhole && from != ChapterTranslationService.AUTO && from.substringBefore('-') != JAPANESE) {
            return Plan.Skip(TranslationStatus.Original(TranslationStatus.Reason.UNSUPPORTED_LANGUAGE))
        }
        val engineFrom = if (from == ChapterTranslationService.AUTO) JAPANESE else from
        if (!readsWhole) TranslationPlanning.notReady(selected.engine, engineFrom, to)?.let { return Plan.Skip(it) }
        val translated = translatedChapter(manga, chapter)
        val own = seriesSettings.of(series)
        val prompt = TranslationPlanning.prompt(global, own?.promptId)
        val spec =
            planning.spec(global, selected, translated, emptyList(), engineFrom, to, own, prompt, rewrite = false)
        val font = preferences.letteringFont().get()
        val byText = listOf(
            spec.engineKey,
            Hash.sha256(spec.prompt.orEmpty()),
            engineFrom,
            to,
            spec.epoch,
            Hash.sha256(termsKey(spec)),
        )
        // A cleaned page's English rewritten by the text engine, whose wording and kept names then decide its pixels
        val rewrite = if (cleans && selected.engine.takesPrompt) {
            ImproveEnglish.prompt(global.prompts, global.improveEnglish, own, chapter.url, chapter.scanlator)
        } else {
            null
        }
        val rewrittenBy = rewrite?.let {
            planning.spec(global, selected, translated, emptyList(), to, to, own, it, true)
        }
            ?.let { listOf(IMPROVED, it.engineKey, Hash.sha256(it.prompt.orEmpty()), Hash.sha256(termsKey(it))) }
            .orEmpty()
        // An engine finding the bubbles translates too, so the text engine, its prompt and the glossary decide nothing
        // there; the epoch stays, since Translate again renews it
        val translatedBy = when {
            reader == null -> byText
            led -> byText + listOf(LED, reader.cacheKey)
            else -> listOf(reader.cacheKey, to, spec.epoch) + listOfNotNull(PageMode.OVERLAID.name.takeIf { cleans }) +
                rewrittenBy
        }
        val decision = (listOf(PIPELINE_VERSION.toString(), font) + translatedBy).joinToString("\u0000")
        val name = (reader?.takeIf { readsWhole } ?: selected.engine).name
        val mode = if (cleans) PageMode.OVERLAID else PageMode.RAW
        val names = if (cleans) glossary.terms(StoredType.MANGA, manga.id) else emptyList()
        val checks = reader != null && !cleans && preferences.pageCheckReadings().get() && models.checksReady()
        return Plan.Run(
            translated,
            engineFrom,
            to,
            name,
            font,
            decision,
            reader,
            // Not the font or the pipeline: a page drawn again asks nothing again
            listOfNotNull(reader?.cacheKey, spec.epoch).joinToString(" "),
            led,
            engines.mangaPagesCharge(),
            mode,
            names,
            rewrite,
            checks,
            if (readsWhole && from == ChapterTranslationService.AUTO) from else engineFrom,
        )
    }

    // The user's own terms a job swaps or keeps, as the part of a page's key an edit to them misses by
    private fun termsKey(spec: ChapterJobSpec) = spec.terms.filter { it.isUsers }.sortedBy { it.source }
        .joinToString("\u0001") { it.source + "\u0002" + it.target }

    /** Whether the page models are all on the device. */
    fun modelsReady(): Boolean = models.missingBytes() == 0L

    /** Page [index]'s kept file for [image] under [run]: its bytes, empty for a page left as it was, or null. */
    suspend fun stored(run: Plan.Run, index: Int, image: ByteArray): ByteArray? =
        folder.readPage(run.chapter, run.to, index, keyOf(run, image))

    /**
     * Records [run]'s chapter as translated whole, for the details list, once every page is kept, through [session]
     * taken before its pages, so a Clear translations meanwhile drops it. Its name is translated as far as [caller]
     * allows, and only while no engine charges unless [asked], since the engine is read again here. A cleaned chapter
     * was already in the reading language, so is not recorded.
     */
    suspend fun finished(
        run: Plan.Run,
        session: TranslationStorage.Session,
        caller: TranslationCaller,
        asked: Boolean,
    ) {
        if (run.mode != PageMode.RAW) return
        val mayPay = caller.canTranslate && (asked || !engines.mangaPagesCharge())
        session.finish(run.chapter, run.to, names.translate(run.chapter, run.from, run.to, mayPay, caller.wanted))
    }

    /** What a chapter's pages are kept through, taken before they start. */
    fun session(): TranslationStorage.Session = storage.session()

    /**
     * Translates [pages] (each page's index and its original image bytes) that are not kept yet, keeping each as it
     * is done and handing it to [done]: its bytes, or empty for one with nothing to change. A page whose text the
     * engine did not answer is handed nothing and kept nothing, so it is tried again. Returns why the first such page
     * failed, when the engine said.
     */
    suspend fun translate(
        run: Plan.Run,
        pages: List<Pair<Int, suspend () -> ByteArray>>,
        caller: TranslationCaller,
        done: suspend (Int, ByteArray) -> Unit,
    ): ErrorCode? = withIOContext {
        val pending = mutableListOf<Pair<Int, ByteArray>>()
        for ((index, page) in pages) {
            currentCoroutineContext().ensureActive()
            if (!caller.wanted()) return@withIOContext null
            val image = page()
            val kept = stored(run, index, image)
            if (kept != null) done(index, kept) else pending += index to image
        }
        if (pending.isEmpty()) return@withIOContext null
        var firstError: ErrorCode? = null
        val statuses = mutableMapOf<Int, TranslationStatus>()
        val reader = (run.reader as? ReadsImages)?.let {
            GatedImages(it, caller.wanted, ImageAnswers(storage.session(), run.readKey))
        }
        val open: () -> PageReading = when {
            reader == null -> { -> FreePageReader.open(models::fileOf) }
            run.led -> { -> LedPageReader.open(models::fileOf, reader, run.checks) }
            else -> { ->
                VisionPageReader.open(models::fileOf, reader, run.mode, AiEngine.languageName(run.to), run.checks)
            }
        }
        // Stopped once nobody wants the chapter: what was kept stays, the rest is tried again when asked
        try {
            PagePipeline(models::fileOf, painter(run.font), open, raw = run.mode == PageMode.RAW).run(
                wanted = caller.wanted,
                count = pending.size,
                page = { decode(pending[it].second) },
                translate = { at, regions ->
                    if (reader != null && !run.led) {
                        // Translated as it was read, unless a region was left without English even once more alone,
                        // which no rewrite makes whole
                        val whole = regions.none(MissedText::unanswered)
                        statuses[at] = if (whole) {
                            TranslationStatus.Translated(run.engine, run.shownFrom, run.to)
                        } else {
                            TranslationStatus.Original(TranslationStatus.Reason.INCOMPLETE)
                        }
                        val read = if (run.mode == PageMode.OVERLAID) respelled(regions, run) else regions
                        val rewrite = run.rewrite?.takeIf { whole } ?: return@run read
                        val page = pageText.rewrite(
                            run.chapter,
                            read,
                            run.to,
                            rewrite,
                            caller.canTranslate,
                            caller.wanted,
                        )
                        statuses[at] = page.status
                        page.regions
                    } else {
                        val page = pageText.translate(
                            run.chapter,
                            regions,
                            run.from,
                            caller.canTranslate,
                            caller.wanted,
                        )
                        statuses[at] = page.status
                        page.regions
                    }
                },
                done = { at, bitmap ->
                    val (index, image) = pending[at]
                    val bytes = bitmap?.let(::encode) ?: NOTHING
                    // Only a page answered whole is kept: one with a bubble left unanswered would never be asked again
                    val answered = statuses[at] is TranslationStatus.Translated ||
                        statuses[at] is TranslationStatus.Polished ||
                        statuses[at] == TranslationStatus.Off
                    if (!answered) {
                        firstError = firstError ?: (statuses[at] as? TranslationStatus.Original)?.error
                        return@run
                    }
                    // A rewrite that did not land leaves the English as read, which kept would never be improved
                    val improved = statuses[at] is TranslationStatus.Polished || statuses[at] == TranslationStatus.Off
                    if (run.rewrite != null && !improved) return@run
                    folder.writePage(run.chapter, run.to, index, keyOf(run, image), bytes)
                    done(index, bytes)
                },
            )
        } catch (_: Stopped) {
            return@withIOContext null
        }
        firstError
    }

    private fun respelled(regions: List<PageRegion>, run: Plan.Run): List<PageRegion> {
        val spaced = TranslationSegments.isSpaced(run.to)
        return regions.map { it.copy(lettering = GlossarySwap.respell(it.lettering, run.names, spaced)) }
    }

    private fun keyOf(run: Plan.Run, image: ByteArray) =
        Hash.sha256(Hash.sha256(image) + "\u0000" + run.decision).take(KEY_LENGTH)

    // A user's font that has gone letters in the bundled one, as a missing reader font falls back
    private suspend fun painter(font: String): LetterPainter {
        if (font.isNotBlank()) {
            fonts.warm(font)
            fonts.typeface(font)?.let { return LetterPainter(it) }
        }
        return LetterPainter.bundled(context.assets)
    }

    private fun decode(bytes: ByteArray): Raster {
        val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?: error("A page image could not be decoded")
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return Raster(bitmap.width, bitmap.height, pixels)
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
        /** Raised when a change to the pipeline changes the pixels it draws, so every kept page is drawn again. */
        const val PIPELINE_VERSION = 5

        private const val JAPANESE = "ja"

        // In a led reader's page key, so its pages are never taken for the same engine's whole-page reads
        private const val LED = "led"
        private const val IMPROVED = "improved"

        private const val KEY_LENGTH = 16
        private const val QUALITY = 90
        private val NOTHING = ByteArray(0)
    }
}

/** Where [chapter]'s translated pages are kept and which job is theirs. */
fun translatedChapter(manga: Manga, chapter: Chapter) =
    TranslatedChapter(
        EntryId.Manga(manga.id),
        chapter.id,
        manga.source.toString(),
        manga.url,
        chapter.name,
        chapter.url,
    )
