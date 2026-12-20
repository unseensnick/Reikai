package reikai.translate.page

import dev.zacsweers.metro.Inject
import reikai.translate.KeptPage
import reikai.translate.TranslationStorage
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A downloaded manga chapter written as a CBZ of its pages in order: each page's kept translated image where one is,
 * else its original. Nothing is asked of an engine or the phone's models, and the plan records nothing, so a
 * translation under way keeps its pages.
 */
@Inject
class TranslatedPagesExport(
    private val translator: MangaPageTranslator,
    private val devicePages: DevicePages,
    private val storage: TranslationStorage,
) {
    /** How many of a chapter's pages came from its translation. */
    class Written(val translated: Int)

    companion object {
        /** A page's kept translation, else its [original]; an empty kept file is a page left as it was. */
        internal fun exported(kept: KeptPage?, original: ByteArray): ByteArray =
            (kept as? KeptPage.Bytes)?.bytes?.takeIf { it.isNotEmpty() } ?: original
    }

    /** [chapter] of [manga] into [out], or null where its pages are not on the device. */
    suspend fun write(manga: Manga, chapter: Chapter, out: OutputStream): Written? {
        val loader = devicePages.open(chapter, manga) ?: return null
        try {
            val pages = loader.getPages()
            val plan = translator.plan(manga, chapter, keptOnly = true) as? MangaPageTranslator.Plan.Run
            val session = storage.session()
            var translated = 0
            ZipOutputStream(out).use { zip ->
                var at = 0
                eachWithNeighbours(loader, pages) { page, here, beside ->
                    val kept = plan?.let {
                        val part = translator.part(it, page.index, here.bytes, here.read) { below -> beside(below) }
                        translator.kept(it, part, session)
                    }
                    val image = exported(kept, here.bytes)
                    if (image !== here.bytes) translated++
                    val type = ImageUtil.findImageType { image.inputStream() }?.extension ?: "jpg"
                    zip.putNextEntry(ZipEntry("%03d.%s".format(++at, type)))
                    zip.write(image)
                    zip.closeEntry()
                }
            }
            return Written(translated)
        } finally {
            loader.recycle()
        }
    }
}
