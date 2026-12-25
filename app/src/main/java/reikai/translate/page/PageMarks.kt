package reikai.translate.page

/**
 * What a kept page's file says of itself past the end of its picture, where no decoder reads: a mark and a count of one
 * byte. A page left as it was has no picture, so its file is empty, or the mark alone.
 */
internal object PageMarks {

    // Before how many regions of an unfinished page are lettered
    private val LETTERED = "reikai.lettered:".toByteArray()

    // Before how many spots a whole page leaves as drawn, written only where it has any
    private val SPOTS = "reikai.spots:".toByteArray()

    /** What an unfinished page's picture ends with, [count] of its regions lettered. */
    fun lettered(count: Int) = LETTERED + inByte(count)

    /** What a whole page's file ends with where it leaves [count] spots as drawn ([PageRegion.foundEmpty]). */
    fun spots(count: Int) = if (count == 0) ByteArray(0) else SPOTS + inByte(count)

    /** [lettered] as [file] holds it; 0 for a whole page, or one an older version kept, which gives way to any reading. */
    fun letteredOn(file: ByteArray) = countOn(file, LETTERED)

    /** [spots] as [file] holds it. */
    fun spotsOn(file: ByteArray) = countOn(file, SPOTS)

    /** Whether [file] is of a page left as it was, which holds no picture. */
    fun isAsItWas(file: ByteArray) =
        file.isEmpty() || (file.size == SPOTS.size + 1 && spotsOn(file) > 0)

    private fun inByte(count: Int) = count.coerceAtMost(Byte.MAX_VALUE.toInt()).toByte()

    private fun countOn(file: ByteArray, mark: ByteArray): Int {
        val at = file.size - 1 - mark.size
        val marked = at >= 0 && mark.indices.all { file[at + it] == mark[it] }
        return if (marked) file.last().toInt() else 0
    }
}
