package reikai.data

import app.cash.sqldelight.Query
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement

/** json_each walks one chapter's credits. A scan of a stored table would instead walk the library. */
internal fun String.scansStoredRows() = startsWith("SCAN") && !startsWith("SCAN credit VIRTUAL TABLE INDEX ")

/** The detail column of SQLite's `EXPLAIN QUERY PLAN` for [sql], one line per step, in plan order. */
fun SqlDriver.queryPlan(sql: String): List<String> =
    executeQuery(
        identifier = null,
        sql = "EXPLAIN QUERY PLAN $sql",
        mapper = { cursor: SqlCursor ->
            QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getString(3)!!) })
        },
        parameters = 0,
    ).value

/**
 * Hands every query to [inner], keeping the SQL it was given, so a test can plan what a repository ran,
 * and the tables each subscribed query listens to, since a write to any of them re-runs it.
 */
class RecordingDriver(
    private val inner: SqlDriver,
    private val issued: MutableList<String> = mutableListOf(),
) : SqlDriver by inner {

    val listened = mutableSetOf<String>()

    override fun addListener(vararg queryKeys: String, listener: Query.Listener) {
        listened += queryKeys
        inner.addListener(*queryKeys, listener = listener)
    }

    override fun <R> executeQuery(
        identifier: Int?,
        sql: String,
        mapper: (SqlCursor) -> QueryResult<R>,
        parameters: Int,
        binders: (SqlPreparedStatement.() -> Unit)?,
    ): QueryResult<R> {
        issued += sql
        return inner.executeQuery(identifier, sql, mapper, parameters, binders)
    }
}
