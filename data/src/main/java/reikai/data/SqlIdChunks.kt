package reikai.data

/**
 * How many ids one IN list binds, well under the bundled SQLite's 32,766-variable limit. A repository
 * method taking a list of ids reads through [readInChunks] itself, so no caller has to know it.
 */
const val MAX_SQL_IDS_PER_QUERY = 500

/** Every row [read] returns for [ids], one statement per [MAX_SQL_IDS_PER_QUERY] of them. */
suspend fun <I, T> readInChunks(ids: Collection<I>, read: suspend (List<I>) -> List<T>): List<T> =
    ids.chunked(MAX_SQL_IDS_PER_QUERY).flatMap { read(it) }
