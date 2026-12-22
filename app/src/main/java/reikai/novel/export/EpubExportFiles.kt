package reikai.novel.export

import android.content.Context
import android.graphics.Bitmap
import com.hippo.unifile.UniFile
import reikai.data.local.EPUB
import reikai.storage.listOrNull
import reikai.storage.openTruncatingOutputStream
import reikai.storage.recoverReplaced
import reikai.storage.replace
import reikai.storage.validFileName
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Writes the book to [this] from empty, and deletes it when the write fails or is cancelled: a book cut
 * short has no package document, so no reader opens it.
 */
internal suspend fun UniFile.writeOrDelete(context: Context, write: suspend (OutputStream) -> Unit) {
    try {
        openTruncatingOutputStream(context).use { write(it) }
    } catch (e: Throwable) {
        delete()
        throw e
    }
}

/**
 * Writes the book over [this], a file the picker named, only once it is whole in the cache: a document cannot
 * be renamed over, and truncating it first would lose the file the reader chose to replace when an export
 * fails. A failure before the copy deletes [this] only when it was empty, so newly created.
 */
internal suspend fun UniFile.writeBookOver(context: Context, write: suspend (OutputStream) -> Unit) {
    val wasEmpty = length() == 0L
    val whole = File.createTempFile("export", ".epub.part", context.cacheDir)
    try {
        try {
            whole.outputStream().use { write(it) }
        } catch (e: Throwable) {
            if (wasEmpty) delete()
            throw e
        }
        writeOrRestore(context) { out -> whole.inputStream().use { it.copyTo(out) } }
    } finally {
        whole.delete()
    }
}

/**
 * Writes [this] from empty, putting back what it held when the write fails or is cancelled, or deleting it when it held
 * nothing: a document cannot be renamed over, so its earlier contents wait in the cache meanwhile.
 */
internal suspend fun UniFile.writeOrRestore(context: Context, write: suspend (OutputStream) -> Unit) {
    if (length() == 0L) return writeOrDelete(context, write)
    val earlier = File.createTempFile("export", ".epub.old", context.cacheDir)
    try {
        // Copied whole before anything is truncated, so a failed copy leaves the file as it was
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read $uri")
        input.use { from -> earlier.outputStream().use { from.copyTo(it) } }
    } catch (e: Throwable) {
        earlier.delete()
        throw e
    }
    try {
        openTruncatingOutputStream(context).use { write(it) }
    } catch (e: Throwable) {
        // Kept when the file could not be put back, the only whole copy left
        try {
            openTruncatingOutputStream(context).use { out -> earlier.inputStream().use { it.copyTo(out) } }
        } catch (restore: Throwable) {
            e.addSuppressed(restore)
            throw e
        }
        earlier.delete()
        throw e
    }
    earlier.delete()
}

/**
 * Writes the book as [name] in this folder through [replace]: an in-flight file that takes the name once whole,
 * as the manga downloader names its pages, so a failed export again leaves the earlier one readable.
 */
internal suspend fun UniFile.writeBookNamed(context: Context, name: String, write: suspend (OutputStream) -> Unit) {
    // An earlier book a re-export killed between its two renames left set aside goes back first, so this one replaces it
    listOrNull(context)?.let { listed -> recoverReplaced(listed) { it.equals(name, ignoreCase = true) } }
    val _ = replace(context, name) { write(it) }
}

/**
 * The file name a book titled [title] is written as, its [number]th of that title from 2 on, cut so the
 * extension and number always fit the name limit: cutting the whole name dropped `.epub` from a long title.
 */
internal fun epubFileName(title: String, number: Int = 1, extension: String = EPUB): String {
    val tail = (if (number > 1) " ($number)" else "") + extension
    return validFileName(title, tail)
}

/**
 * The names one folder export gives its books, numbered once a title's name is taken, so two novels of one
 * title do not replace each other. Matched ignoring case, as a storage provider's folder does.
 */
internal class EpubFileNames(private val extension: String = EPUB) {
    private val taken = HashSet<String>()

    fun next(title: String): String =
        generateSequence(1) { it + 1 }.map { epubFileName(title, it, extension) }.first { taken.add(it.lowercase()) }
}

/**
 * The cover as a book carries it, and a picture as the viewer's Save writes it: a JPEG, or a PNG when it has
 * transparency, both EPUB core types.
 */
internal fun coverPicture(bitmap: Bitmap): ExportPicture {
    val png = bitmap.hasAlpha()
    val bytes = ByteArrayOutputStream().also {
        bitmap.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, COVER_QUALITY, it)
    }.toByteArray()
    return ExportPicture(bytes, if (png) "image/png" else "image/jpeg")
}

private const val COVER_QUALITY = 95
