package reikai.translate.page.image

/**
 * A mask over a [width] by [height] page whose set pixels all lie in [win]: [bits] holds [win] row by row and every
 * pixel outside it is unset. An operation works on the box round the set pixels and the reach of its kernel, so a
 * bubble's mask costs a bubble's worth of work, never a page's.
 */
class Mask(val width: Int, val height: Int, val win: Box, val bits: BooleanArray) {
    init {
        require(bits.size == win.area) { "${bits.size} bits for $win" }
    }

    val page get() = Box(0, 0, width, height)

    /** Whether the pixel at page index [p] is set. */
    operator fun get(p: Int): Boolean {
        val y = p / width
        return get(p - y * width, y)
    }

    operator fun get(x: Int, y: Int) =
        x >= win.left && x < win.right && y >= win.top && y < win.bottom &&
            bits[(y - win.top) * win.width + x - win.left]

    /** The page index of [win]'s [k]th pixel. */
    fun at(k: Int) = (win.top + k / win.width) * width + win.left + k % win.width

    /** Each set pixel's page index, in page order. */
    inline fun forEachSet(action: (Int) -> Unit) {
        for (k in bits.indices) if (bits[k]) action(at(k))
    }

    fun count() = bits.count { it }

    fun isEmpty() = bits.none { it }

    /** The box round the set pixels, right and bottom exclusive, or null when none is set. */
    fun extent(): Box? {
        var left = win.width
        var top = win.height
        var right = -1
        var bottom = -1
        for (k in bits.indices) {
            if (!bits[k]) continue
            val x = k % win.width
            val y = k / win.width
            if (x < left) left = x
            if (x > right) right = x
            if (y < top) top = y
            if (y > bottom) bottom = y
        }
        return if (right < 0) null else Box(win.left + left, win.top + top, win.left + right + 1, win.top + bottom + 1)
    }

    /** The bits over [box], which may reach past [win]: unset outside it. */
    fun crop(
        box: Box,
    ): BooleanArray = BooleanArray(box.area) { this[box.left + it % box.width, box.top + it / box.width] }

    /** The same pixels on the box round them. */
    fun tight(): Mask = extent()?.let { Mask(width, height, it, crop(it)) } ?: none()

    /** Both masks' set pixels. */
    operator fun plus(other: Mask): Mask {
        if (other.isEmpty()) return this
        if (isEmpty()) return other
        val box = win union other.win
        return Mask(width, height, box, crop(box)).also { joined -> other.forEachSet { joined[it] = true } }
    }

    /** Sets the pixel at page index [p], which must lie in [win]. */
    operator fun set(p: Int, value: Boolean) {
        val y = p / width
        val x = p - y * width
        require(x >= win.left && x < win.right && y >= win.top && y < win.bottom) { "($x, $y) outside $win" }
        bits[(y - win.top) * win.width + x - win.left] = value
    }

    /** Sets [target], a page-sized array, wherever this mask is set. */
    fun into(target: BooleanArray) = forEachSet { target[it] = true }

    /** The mask as a page-sized array. */
    fun toPage() = BooleanArray(width * height).also(::into)

    /** An empty mask on the same page. */
    fun none() = empty(width, height)

    companion object {
        /** The pixels of [win] that [set] picks by page index; a box of no size picks none. */
        inline fun of(width: Int, height: Int, win: Box, set: (Int) -> Boolean): Mask {
            if (win.width <= 0 || win.height <= 0) return empty(width, height)
            val bits = BooleanArray(win.area)
            var k = 0
            for (y in win.top until win.bottom) {
                val row = y * width
                for (x in win.left until win.right) bits[k++] = set(row + x)
            }
            return Mask(width, height, win, bits)
        }

        /** A page-sized array as a mask over the whole page. */
        fun page(width: Int, height: Int, bits: BooleanArray) = Mask(width, height, Box(0, 0, width, height), bits)

        fun empty(width: Int, height: Int) = Mask(width, height, Box(0, 0, 0, 0), BooleanArray(0))
    }
}

/** Real values over [win] of a page [width] wide, as a distance map gives them; 0 outside [win]. */
class Field(val width: Int, val height: Int, val win: Box, val values: FloatArray) {

    operator fun get(p: Int): Float {
        val y = p / width
        val x = p - y * width
        if (x < win.left || x >= win.right || y < win.top || y >= win.bottom) return 0f
        return values[(y - win.top) * win.width + x - win.left]
    }

    /** The page index of [win]'s [k]th pixel. */
    fun at(k: Int) = (win.top + k / win.width) * width + win.left + k % win.width

    fun max() = values.maxOrNull() ?: 0f

    /** The page index of the first largest value in page order, or null for no values. */
    fun argmax(): Int? = values.indices.maxByOrNull { values[it] }?.let(::at)

    /** The values as a page-sized array. */
    fun toPage() = FloatArray(width * height).also { out -> for (k in values.indices) out[at(k)] = values[k] }
}
