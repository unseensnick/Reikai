package reikai.domain.download

import java.io.File

/**
 * A mark on disk that a download index holds a change its saved copy does not, for both types' indexes. They save a
 * second after the last change, so an app killed in between came back to the older copy, which a Manual index then
 * never checked against the folders. One found at the start means the saved copy is scanned again.
 */
class UnsavedIndexMark(private val file: File) {

    private var changes = 0

    val isSet: Boolean get() = file.exists()

    /** Sets the mark for a change, answering which one it is, for [saved]. */
    @Synchronized
    fun changed(): Int {
        file.parentFile?.mkdirs()
        val _ = runCatching { file.createNewFile() }
        return ++changes
    }

    /** Clears the mark once the index holding [change] is saved, unless another has come since. */
    @Synchronized
    fun saved(change: Int) {
        if (change == changes) file.delete()
    }
}
