package reikai.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import eu.kanade.tachiyomi.util.storage.DiskUtil.NOMEDIA_FILE
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.createNew
import reikai.storage.deleteFile
import reikai.storage.list
import reikai.storage.rename
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.i18n.MR
import java.io.IOException

/**
 * Gives a manga chapter whose pages are all in its final name, as an archive or as its folder. Throws when any
 * step fails, with the pages still in the in-flight folder, so the download reads as failed and a retry resumes.
 */
object FinishedChapterFolder {

    /**
     * Archives [folder]'s files through [archive] as "[name].cbz" and deletes the folder, or renames the folder
     * to [name] with no [archive]. The listing archived must hold [pageCount] pages itself: it is a later one
     * than the check that ended the download, and the folder is deleted on the strength of it.
     */
    fun place(
        context: Context,
        mangaDir: UniFile,
        name: String,
        folder: UniFile,
        pageCount: Int,
        archive: ((zip: UniFile, files: List<UniFile>) -> Unit)?,
    ) {
        if (archive == null) {
            if (!folder.rename(name)) throw IOException("Could not name the folder of $name")
            return
        }
        val files = folder.list(context)
        val listed = countPages(files)
        if (listed != pageCount) throw IOException("Listed $listed of $pageCount pages of $name")

        val zipName = "$name.cbz$IN_FLIGHT_SUFFIX"
        // A file only, and never one handed back: another chapter can be named like the archive, and then this is the
        // folder its pages are downloading into
        val _ = mangaDir.findFile(zipName)?.deleteFile()
        val zip = try {
            mangaDir.createNew(context, zipName)
        } catch (e: IOException) {
            throw IOException(context.stringResource(MR.strings.download_cbz_create_error), e)
        }
        try {
            // In reading order, so the archive reads sequentially (mihonapp/mihon#4208)
            archive(
                zip,
                files.sortedWith { first, second ->
                    first.name.orEmpty().compareToCaseInsensitiveNaturalOrder(second.name.orEmpty())
                },
            )
            if (!zip.rename("$name.cbz")) throw IOException("Could not name the archive of $name")
        } catch (e: Throwable) {
            zip.delete()
            throw e
        }
        folder.delete()
    }

    /** The pages among [files]; a page split in several counts by its first part. */
    fun countPages(files: List<UniFile>): Int = files.count {
        val name = it.name.orEmpty()
        when {
            name == COMIC_INFO_FILE || name == NOMEDIA_FILE -> false
            name.endsWith(".tmp") -> false
            name.contains("__") && !name.endsWith("__001.jpg") -> false
            else -> true
        }
    }
}
