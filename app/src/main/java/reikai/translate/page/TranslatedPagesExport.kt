package reikai.translate.page

import dev.zacsweers.metro.Inject
import eu.kanade.domain.manga.model.getComicInfo
import nl.adaptivity.xmlutil.serialization.XML
import reikai.translate.BookCredits
import reikai.translate.Consent
import reikai.translate.ExportedAs
import reikai.translate.KeptPage
import reikai.translate.PartResult
import reikai.translate.TranslationCaller
import reikai.translate.TranslationStorage
import reikai.translate.UnreadableTranslation
import reikai.translate.fold
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A downloaded manga chapter written as a CBZ of its pages in order: each page as the reader shows it translated where
 * it is, else its original, with a ComicInfo crediting the engines and marked machine-translated as the EPUB export is.
 * Nothing is asked of an engine, so nothing is spent.
 */
@Inject
class TranslatedPagesExport(
    private val translator: MangaPageTranslator,
    private val devicePages: DevicePages,
    private val storage: TranslationStorage,
    private val deviceRuns: DeviceChapterRuns,
    private val sources: SourceManager,
    private val xml: XML,
) {
    /** How many of a chapter's pages came from its translation, and how the export took the chapter. */
    class Written(val translated: Int, val exportedAs: ExportedAs) {
        /** The chapter, counted when it was left in its original. */
        val leftOriginal: Int get() = if (exportedAs == ExportedAs.ORIGINAL) 1 else 0

        /** The chapter, counted when only some of its pages were translated. */
        val partly: Int get() = if (exportedAs == ExportedAs.PARTLY) 1 else 0
    }

    companion object {
        /**
         * A page's kept translation, else its [original]; a kept file with no picture is a page left as it was. A kept
         * page that could not be read throws, so the chapter's earlier export is not replaced by one of originals.
         */
        internal fun exported(kept: KeptPage?, original: ByteArray): ByteArray = kept?.fold(
            kept = { it.takeUnless(PageMarks::isAsItWas) ?: original },
            none = { original },
            unknown = { throw UnreadableTranslation() },
        ) ?: original
    }

    /** [chapter] of [manga] into [out] while [wanted], or null where its pages are not on the device. */
    suspend fun write(manga: Manga, chapter: Chapter, out: OutputStream, wanted: () -> Boolean): Written? {
        val plan = translator.plan(manga, chapter, keptOnly = true)
        // Read before a page is written, so a chapter whose stored translation cannot be read fails at once
        val skipped = (plan as? MangaPageTranslator.Plan.Skip)
            ?.let { if (it.inReadingLanguage) ExportedAs.AS_WRITTEN else ExportedAs.of(it.status) }
        val run = plan as? MangaPageTranslator.Plan.Run
        // Run as the reader runs a chapter nobody agreed to pay for, so a page read before is drawn again for free
        // after a draw change; with the page models away, as the reader would not draw, only what was kept is read
        val ran = run?.let {
            val draws = withIOContext { translator.modelsReady() }
            deviceRuns.run(it, chapter, manga, TranslationCaller(Consent.KeptOnly, wanted = wanted), draws)
                ?: return null
        }
        val loader = devicePages.open(chapter, manga) ?: return null
        try {
            val pages = loader.getPages()
            // A download emptied since has no book to write
            if (pages.isEmpty()) return null
            // The run's own parts, so a page is read under the key it was kept under
            val parts = ran?.parts.orEmpty().associateBy { it.index }
            val session = storage.session()
            var translated = 0
            var asWritten = 0
            ZipOutputStream(out).use { zip ->
                pages.forEachIndexed { at, page ->
                    val original = loader.bytesOf(page)
                    val part = parts[page.index]
                    val found = run?.let { r -> part?.let { translator.kept(r, it, session) } }
                    // A page not drawn anew yet goes as the reader shows it: as held before Translate again, else lettered
                    // from a first reading alone
                    val kept = if (found == KeptPage.None && run != null && part != null) {
                        translator.previous(run, part, session)
                    } else {
                        found
                    }
                    val image = exported(kept, original)
                    if (image !== original) {
                        translated++
                    } else if (kept?.fold({ true }, { false }, { false }) == true) {
                        asWritten++
                    }
                    val type = ImageUtil.findImageType { image.inputStream() }?.extension ?: "jpg"
                    zip.putNextEntry(ZipEntry("%03d.%s".format(at + 1, type)))
                    zip.write(image)
                    zip.closeEntry()
                }
                if (run != null && translated > 0) {
                    val credits = BookCredits().apply { engines(run, ran).forEach(::credit) }
                    credits.mark?.let { mark ->
                        zip.putNextEntry(ZipEntry(COMIC_INFO_FILE))
                        val info = comicInfo(manga, chapter, run.to, credits.translators, mark)
                        zip.write(xml.encodeToString(ComicInfo.serializer(), info).toByteArray())
                        zip.closeEntry()
                    }
                }
            }
            val exportedAs = skipped ?: when {
                asWritten == pages.size -> ExportedAs.AS_WRITTEN
                translated + asWritten == pages.size -> ExportedAs.TRANSLATION
                translated > 0 -> ExportedAs.PARTLY
                // A scanlation in the reading language that no page reader here can clean
                run?.mode == PageMode.OVERLAID && !run.readsWhole -> ExportedAs.AS_WRITTEN
                else -> ExportedAs.ORIGINAL
            }
            return Written(translated, exportedAs)
        } finally {
            loader.recycle()
        }
    }

    // The engines whose answers the run kept or drew, as the reader line credits them; with nothing run, the plan's
    private fun engines(run: MangaPageTranslator.Plan.Run, ran: DeviceChapterRuns.Ran?) =
        ran?.results.orEmpty().filterIsInstance<PartResult.Whole>().map { it.engine }.ifEmpty {
            ran?.parts.orEmpty().map { part -> part.note?.engine ?: run.engine }
        }.distinct().ifEmpty { listOf(run.engine) }

    // The scanlation group kept beside the engines, whose pages these are underneath
    private suspend fun comicInfo(manga: Manga, chapter: Chapter, to: String, engines: List<String>, mark: String) =
        getComicInfo(manga, chapter, emptyList(), null, sources.getOrStub(manga.source).name).copy(
            web = null,
            translator = ComicInfo.Translator(
                (listOfNotNull(chapter.scanlator) + engines).filter(String::isNotBlank).joinToString(", "),
            ),
            languageISO = ComicInfo.LanguageISO(to),
            notes = ComicInfo.Notes(mark),
        )
}
