package reikai.data.download

import eu.kanade.tachiyomi.util.storage.saveTo
import okhttp3.Response
import java.io.IOException
import java.io.OutputStream

/**
 * Resumes a page image cut off partway only where what comes back continues the bytes on disk. A
 * source that decrypts or unscrambles images in an interceptor sees the shortened answer as a whole
 * file and decodes it from its own start, so appending it keeps the first part and garbles the rest.
 * The resumed request starts [OVERLAP] bytes early, and those must come back as stored, and the answer's
 * range must run to the image's end, or the image is fetched whole instead.
 */
object ResumedImageDownload {

    const val OVERLAP = 1024

    /**
     * Writes the image into [open]'s stream, appended to the [existingSize] bytes on disk when the answer
     * continues them, and returns the response whose body was written, consumed. [stored] reads at most
     * [OVERLAP] bytes, the file's tail from an offset, never the whole image; [fetch] asks the source
     * from an offset, 0 for the whole image.
     */
    suspend fun write(
        existingSize: Long,
        stored: (from: Long) -> ByteArray,
        fetch: suspend (from: Long) -> Response,
        open: (append: Boolean) -> OutputStream,
    ): Response {
        val from = if (existingSize > OVERLAP) existingSize - OVERLAP else 0L
        val response = fetch(from)
        if (from == 0L || response.code != 206) return response.saveWhole(open)
        response.closeOnFailure {
            val body = response.body.source()
            val expected = stored(from)
            val continues = response.isRestFrom(from) == true &&
                body.request(expected.size.toLong()) &&
                body.readByteArray(expected.size.toLong()).contentEquals(expected)
            if (continues) return response.also { body.saveTo(open(true)) }
        }
        response.close()
        return fetch(0L).saveWhole(open)
    }

    private fun Response.saveWhole(open: (append: Boolean) -> OutputStream): Response = also {
        closeOnFailure {
            // A source that packs pages in one file asks for a slice itself, and gets just that
            val askedWhole = request.header("Range") == null
            if (code == 206 && askedWhole &&
                isRestFrom(0L) == false
            ) {
                throw IOException("Only part of the image came back")
            }
            body.source().saveTo(open(false))
        }
    }

    /** Whether this partial answer is everything from [start] to the image's end, or null when it does not say. */
    private fun Response.isRestFrom(start: Long): Boolean? {
        val (first, last, total) = header("Content-Range")?.let(CONTENT_RANGE::find)?.destructured ?: return null
        return first.toLongOrNull() == start && last.toLongOrNull()?.plus(1) == total.toLongOrNull()
    }

    private val CONTENT_RANGE = Regex("""^bytes (\d+)-(\d+)/(\d+)$""")

    // The caller's `use` only reaches a response this returns, so one a failed write leaves is closed here.
    private inline fun Response.closeOnFailure(write: () -> Unit) {
        try {
            write()
        } catch (e: Throwable) {
            close()
            throw e
        }
    }
}
