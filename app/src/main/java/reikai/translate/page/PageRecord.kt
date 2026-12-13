package reikai.translate.page

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * A page's read as kept beside its drawn file: its regions lettered with their answers and the detector's mask of its
 * lettering, so a change to the draw alone draws the page again from it, asking nothing again. The mask is in the
 * pixels of the page as decoded, so a record is taken only for a page whose part has the size it was made at.
 */
internal object PageRecord {

    // The mask as the lengths of its alternating runs, unmarked first, row by row
    @Serializable
    private class Kept(val width: Int, val height: Int, val regions: List<PageRegion>, val runs: IntArray)

    fun encode(read: PageRead, width: Int, height: Int): ByteArray {
        val runs = mutableListOf<Int>()
        var marked = false
        var length = 0
        for (bit in read.core) {
            if (bit != marked) {
                runs += length
                marked = bit
                length = 0
            }
            length++
        }
        runs += length
        return json.encodeToString(Kept.serializer(), Kept(width, height, read.regions, runs.toIntArray()))
            .toByteArray()
    }

    /** The read kept in [bytes] for a page decoded at [width] by [height]; null for another size or a broken record. */
    fun decode(bytes: ByteArray, width: Int, height: Int): PageRead? {
        val kept = try {
            json.decodeFromString(Kept.serializer(), bytes.decodeToString())
        } catch (_: SerializationException) {
            return null
        }
        if (kept.width != width || kept.height != height || kept.runs.any { it < 0 }) return null
        // The mask is the decoded page's, which a decoder shrinking a page may round a pixel larger each way
        val pixels = kept.runs.sumOf { it.toLong() }
        if (pixels !in width.toLong() * height..(width + 1L) * (height + 1)) return null
        val core = BooleanArray(pixels.toInt())
        var at = 0
        kept.runs.forEachIndexed { i, length ->
            if (i % 2 == 1) core.fill(true, at, at + length)
            at += length
        }
        return PageRead(kept.regions, core, recorded = true)
    }

    private val json = Json { ignoreUnknownKeys = true }
}
