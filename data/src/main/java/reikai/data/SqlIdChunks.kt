package reikai.data

import app.cash.sqldelight.Query
import app.cash.sqldelight.async.coroutines.awaitAsList
import reikai.data.chapter.ReleaseLedger
import reikai.domain.library.StoredType
import tachiyomi.data.Database

/**
 * How many ids one IN list binds, well under the bundled SQLite's 32,766-variable limit. A repository
 * method taking a list of ids reads through [readInChunks] itself, so no caller has to know it.
 */
const val MAX_SQL_IDS_PER_QUERY = 500

/** Every row [read] returns for [ids], one statement per [MAX_SQL_IDS_PER_QUERY] of them. */
suspend fun <I, T> readInChunks(ids: Collection<I>, read: suspend (List<I>) -> List<T>): List<T> =
    ids.chunked(MAX_SQL_IDS_PER_QUERY).flatMap { read(it) }

/** Migration can include retained originals, never the destination kept only for undo.
 * Backup uses a narrower projection and preserves all rows until it checks their file claims. */
internal class ChapterBatches<T : Any>(
    private val database: Database,
    private val type: StoredType,
    private val owner: (T) -> Long,
    private val id: (T) -> Long,
    private val select: (List<Long>, Long) -> Query<T>,
    private val export: (List<Long>) -> Query<T>,
) {
    suspend fun read(ids: List<Long>, retained: Boolean) = byOwner(ids) { chunk ->
        val rows = select(chunk, if (retained) 1L else 0L).awaitAsList()
        if (!retained) return@byOwner rows
        val excluded = ReleaseLedger(database).displaced(type, chunk)
        rows.filterNot { id(it) in excluded }
    }

    suspend fun backup(ids: List<Long>) = byOwner(ids) { export(it).awaitAsList() }

    private suspend fun byOwner(ids: List<Long>, read: suspend (List<Long>) -> List<T>) =
        readInChunks(ids.distinct(), read).groupBy(owner)
}
