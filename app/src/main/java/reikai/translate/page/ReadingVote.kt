package reikai.translate.page

import java.text.Normalizer

/**
 * Check readings' vote: the phone's two recognisers, PP-OCRv5's and manga-ocr, against an image-reading engine's
 * transcription. Neither reads as well as the engine, so neither checks it alone; a character is suspect only where
 * both read another one in its place, or both lack it between text they match. A longer gap, or one at an end, is
 * never suspect, since a crop cutting text off leaves those.
 */
internal object ReadingVote {

    /** The characters of [vision], as [normalized], that both recognisers read another way. */
    fun suspects(vision: String, recogniser: String, mangaOcr: String): List<Int> {
        val read = normalized(vision)
        if (read.isEmpty()) return emptyList()
        return (replaced(read, normalized(recogniser)) intersect replaced(read, normalized(mangaOcr))).sorted()
    }

    /**
     * The characters of [vision] a lone [recogniser] reads another way, as Korean has only one recogniser; none where
     * it disputes half or more of [first], the reading the vote is on, since a recogniser that differs on most of a
     * reading cannot read that lettering (a brush-drawn sound effect) rather than catching a slip in it.
     */
    fun alone(vision: String, recogniser: String, first: String): Int {
        val heard = normalized(recogniser)
        val read = normalized(first)
        if (read.isEmpty() || 2 * replaced(read, heard).size >= read.size) return 0
        return replaced(normalized(vision), heard).size
    }

    /** Python's `difflib.SequenceMatcher(None, a, b, autojunk=False).ratio()` over [a] and [b] as [normalized]. */
    fun similarity(a: String, b: String): Double {
        val x = normalized(a)
        val y = normalized(b)
        if (x.isEmpty() && y.isEmpty()) return 1.0
        val same = opcodes(x, y).filter { it.tag == Tag.EQUAL }.sumOf { it.aEnd - it.aStart }
        return 2.0 * same / (x.size + y.size)
    }

    /** The longest run of characters [a] and [b] share, both as [normalized]. */
    fun longestRun(a: String, b: String): Int {
        val x = normalized(a)
        val y = normalized(b)
        return longestMatch(x, positionsOf(y), 0, x.size, 0, y.size).third
    }

    /** [text] as the vote compares it: NFKC, with spaces, punctuation and long vowel marks left out. */
    fun normalized(text: String): IntArray =
        Normalizer.normalize(text, Normalizer.Form.NFKC).codePoints().filter { it !in IGNORED }.toArray()

    /**
     * Whether neither recogniser read a character of [vision], both having read something else or nothing: what they do
     * over bare art, where they read 73 of 74 true Japanese and Chinese regions in part at least. A reading of marks alone
     * (`ーー！`) has no character to go unread.
     */
    fun isUnheard(vision: String, recogniser: String, mangaOcr: String): Boolean {
        val read = originals(vision)
        val heard = originals(recogniser) + originals(mangaOcr)
        return read.isNotEmpty() && read.none { it in heard }
    }

    /** The original script's characters in [text], [normalized], katakana as hiragana (ドン read as どん). */
    fun originals(text: String): Set<Int> = normalized(text)
        .filter { MissedText.hasOriginal(String(Character.toChars(it))) }
        .map { if (it in KATAKANA) it - KANA_SHIFT else it }
        .toSet()

    /** [text] in NFKC without its spaces and line breaks, for a comparison to the letter. */
    fun bare(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)

    private fun replaced(read: IntArray, other: IntArray): Set<Int> {
        val ops = opcodes(read, other)
        val out = mutableSetOf<Int>()
        ops.forEachIndexed { k, op ->
            val inner = k in 1 until ops.lastIndex && ops[k - 1].tag == Tag.EQUAL && ops[k + 1].tag == Tag.EQUAL
            val gap = op.tag == Tag.DELETE && op.aEnd - op.aStart <= MAX_INNER_GAP && inner
            if (op.tag == Tag.REPLACE || gap) out += op.aStart until op.aEnd
        }
        return out
    }

    enum class Tag { EQUAL, REPLACE, DELETE, INSERT }

    data class Opcode(val tag: Tag, val aStart: Int, val aEnd: Int, val bStart: Int, val bEnd: Int)

    /** Python's `difflib.SequenceMatcher(None, a, b, autojunk=False).get_opcodes()`, which the spike measured with. */
    fun opcodes(a: IntArray, b: IntArray): List<Opcode> {
        var i = 0
        var j = 0
        val out = mutableListOf<Opcode>()
        for ((ai, bj, size) in matchingBlocks(a, b)) {
            val tag = when {
                i < ai && j < bj -> Tag.REPLACE
                i < ai -> Tag.DELETE
                j < bj -> Tag.INSERT
                else -> null
            }
            if (tag != null) out += Opcode(tag, i, ai, j, bj)
            i = ai + size
            j = bj + size
            if (size > 0) out += Opcode(Tag.EQUAL, ai, i, bj, j)
        }
        return out
    }

    private fun matchingBlocks(a: IntArray, b: IntArray): List<Triple<Int, Int, Int>> {
        val positions = positionsOf(b)
        val queue = ArrayDeque(listOf(intArrayOf(0, a.size, 0, b.size)))
        val found = mutableListOf<Triple<Int, Int, Int>>()
        while (queue.isNotEmpty()) {
            val (aLow, aHigh, bLow, bHigh) = queue.removeLast()
            val (i, j, k) = longestMatch(a, positions, aLow, aHigh, bLow, bHigh)
            if (k == 0) continue
            found += Triple(i, j, k)
            if (aLow < i && bLow < j) queue += intArrayOf(aLow, i, bLow, j)
            if (i + k < aHigh && j + k < bHigh) queue += intArrayOf(i + k, aHigh, j + k, bHigh)
        }
        found.sortWith(compareBy({ it.first }, { it.second }))
        // Adjacent blocks joined, as difflib reports them
        val joined = mutableListOf<Triple<Int, Int, Int>>()
        for (block in found) {
            val last = joined.lastOrNull()
            if (last != null && last.first + last.third == block.first && last.second + last.third == block.second) {
                joined[joined.lastIndex] = Triple(last.first, last.second, last.third + block.third)
            } else {
                joined += block
            }
        }
        return joined + Triple(a.size, b.size, 0)
    }

    // Each character of [b] with the places it stands, in order
    private fun positionsOf(b: IntArray): Map<Int, List<Int>> {
        val positions = mutableMapOf<Int, MutableList<Int>>()
        b.forEachIndexed { index, c -> positions.getOrPut(c, ::mutableListOf) += index }
        return positions
    }

    // The longest run a[i, i+k) == b[j, j+k) in the ranges, the earliest in a and then in b on a tie
    private fun longestMatch(
        a: IntArray,
        positions: Map<Int, List<Int>>,
        aLow: Int,
        aHigh: Int,
        bLow: Int,
        bHigh: Int,
    ): Triple<Int, Int, Int> {
        var bestI = aLow
        var bestJ = bLow
        var bestSize = 0
        var runs = mutableMapOf<Int, Int>()
        for (i in aLow until aHigh) {
            val next = mutableMapOf<Int, Int>()
            for (j in positions[a[i]].orEmpty()) {
                if (j < bLow) continue
                if (j >= bHigh) break
                val k = (runs[j - 1] ?: 0) + 1
                next[j] = k
                if (k > bestSize) {
                    bestI = i - k + 1
                    bestJ = j - k + 1
                    bestSize = k
                }
            }
            runs = next
        }
        return Triple(bestI, bestJ, bestSize)
    }

    const val MAX_INNER_GAP = 2
    private val KATAKANA = 0x30A1..0x30F6
    private const val KANA_SHIFT = 0x60

    private val IGNORED = "\t\n\u000B\u000C\r  　、。,.!?！？…・()（）「」:：ー〜~".codePoints().toArray().toSet()
}
