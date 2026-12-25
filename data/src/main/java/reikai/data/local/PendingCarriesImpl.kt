package reikai.data.local

import app.cash.sqldelight.async.coroutines.awaitAsList
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.data.toDbValue
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.local.PendingCarries
import tachiyomi.data.Database
import tachiyomi.data.Local_move_pending

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class PendingCarriesImpl(private val database: Database) : PendingCarries {

    private val queries = database.local_moveQueries

    override suspend fun dropLeadingTo(type: StoredType, owner: Long, urls: Collection<String>?): List<MovedChapter> =
        database.transactionWithResult {
            val rows = queries.pendingCarries().awaitAsList().filter { it.content_type == type.toDbValue() }
            val chain = mutableListOf<Local_move_pending>()
            var into = rows.filter { it.to_owner == owner && (urls == null || it.to_url in urls) }
            // Back through the moves before, each landing where the one after it started
            while (into.isNotEmpty()) {
                chain += into
                into = rows.filter { row -> row !in chain && into.any { row._id < it._id && it.startsWhere(row) } }
            }
            if (chain.isNotEmpty()) queries.forgetPendingCarries(chain.map { it._id })
            chain.map { it.toMoved() }
        }

    override suspend fun leaving(type: StoredType, owner: Long, urls: Collection<String>): Set<String> =
        queries.pendingCarries().awaitAsList().filter {
            it.content_type == type.toDbValue() && it.from_owner == owner && it.from_url in urls &&
                (it.to_owner != owner || it.to_url != it.from_url)
        }.mapTo(HashSet()) { it.from_url }

    private fun Local_move_pending.startsWhere(earlier: Local_move_pending) =
        from_owner == earlier.to_owner && from_series == earlier.to_series && from_url == earlier.to_url
}

/** A pending carry's row as the move it records. */
internal fun Local_move_pending.toMoved() = MovedChapter(from_owner, from_series, from_url, to_owner, to_series, to_url)
