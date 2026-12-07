package reikai.translate.page.image

/**
 * The part of a page a mask operation needs: the box round the mask's set pixels, grown by a margin and held to the
 * page. Outside it every pixel is unset, so an operation that reaches no further than the margin gives the same
 * answer worked on the box alone as on the whole page, while a bubble's mask no longer costs a page's worth of work.
 */
internal class Local private constructor(val win: Box, private val width: Int, private val height: Int) {

    fun crop(mask: BooleanArray) = BooleanArray(win.area) { mask[at(it)] }

    fun paste(local: BooleanArray) = BooleanArray(width * height).also { out ->
        for (k in local.indices) if (local[k]) out[at(k)] = true
    }

    fun paste(local: FloatArray) = FloatArray(width * height).also { out ->
        for (k in local.indices) out[at(k)] = local[k]
    }

    fun paste(local: IntArray) = IntArray(width * height).also { out ->
        for (k in local.indices) out[at(k)] = local[k]
    }

    /** The page index of the box's [k]th pixel. */
    fun at(k: Int) = (win.top + k / win.width) * width + win.left + k % win.width

    companion object {
        /** [mask]'s part with [margin] round it, null when nothing is set. */
        fun of(mask: BooleanArray, width: Int, height: Int, margin: Int): Local? {
            var left = width
            var top = height
            var right = -1
            var bottom = -1
            for (p in mask.indices) {
                if (!mask[p]) continue
                val x = p % width
                val y = p / width
                if (x < left) left = x
                if (x > right) right = x
                if (y < top) top = y
                if (y > bottom) bottom = y
            }
            if (right < 0) return null
            val win = Box(
                maxOf(0, left - margin),
                maxOf(0, top - margin),
                minOf(width, right + 1 + margin),
                minOf(height, bottom + 1 + margin),
            )
            return Local(win, width, height)
        }
    }
}
