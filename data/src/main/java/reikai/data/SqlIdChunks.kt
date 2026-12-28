package reikai.data

/**
 * How many ids one IN list binds, well under the bundled SQLite's 32,766-variable limit. A repository
 * method taking a list of ids reads through [readInChunks] itself, so no caller has to know it.
 */
const val MAX_SQL_IDS_PER_QUERY = 500

/** Every row [read] returns for [ids], one statement per [MAX_SQL_IDS_PER_QUERY] of them. */
suspend fun <I, T> readInChunks(ids: Collection<I>, read: suspend (List<I>) -> List<T>): List<T> =
    ids.chunked(MAX_SQL_IDS_PER_QUERY).flatMap { read(it) }

/** One list per owner even if a selection repeats an ID across two SQLite batches. */
internal suspend fun <T> readByOwner(
    ids: List<Long>,
    owner: (T) -> Long,
    read: suspend (List<Long>) -> List<T>,
): Map<Long, List<T>> = readInChunks(ids.distinct(), read).groupBy(owner)
