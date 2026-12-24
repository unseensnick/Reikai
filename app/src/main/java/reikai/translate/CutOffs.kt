package reikai.translate

import java.util.concurrent.ConcurrentHashMap

/**
 * The text answers each engine that charges cut off at their cap under one tap on one chapter, in the order they
 * arrive, whichever of the chapter's parts asked. One such answer costs a whole cap and ends only what asked it, as a
 * single odd page must not keep the pages after it from being asked; [MOST] with none complete between them are a
 * model that runs away on whatever it is sent, which is asked nothing more until another tap.
 */
class CutOffs {
    private val inARow = ConcurrentHashMap<String, Int>()

    /** Whether the engine keyed [engineKey] is asked nothing more. */
    fun stops(engineKey: String) = (inARow[engineKey] ?: 0) >= MOST

    /** Counts an answer of the engine keyed [engineKey], [whole] or cut off; one already stopped stays so. */
    fun add(engineKey: String, whole: Boolean) {
        val _ = inARow.compute(engineKey) { _, before ->
            val count = before ?: 0
            if (count >= MOST) {
                count
            } else if (whole) {
                0
            } else {
                count + 1
            }
        }
    }

    private companion object {
        const val MOST = 2
    }
}
