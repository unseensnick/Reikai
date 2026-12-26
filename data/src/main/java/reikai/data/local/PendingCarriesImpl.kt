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
import reikai.domain.local.PendingCarry
import tachiyomi.data.Database
import tachiyomi.data.Local_move_pending

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class PendingCarriesImpl(private val database: Database) : PendingCarries {

    private val queries = database.local_moveQueries

    override suspend fun all(): List<PendingCarry> = queries.pendingCarries().awaitAsList().map { row ->
        PendingCarry(row._id, StoredType.entries.first { it.toDbValue() == row.content_type }, row.toMoved())
    }

    override suspend fun drop(carries: List<PendingCarry>) {
        if (carries.isNotEmpty()) queries.forgetPendingCarries(carries.map { it.id })
    }

    override suspend fun chapterAt(type: StoredType, owner: Long, url: String) =
        database.localChapterId(type, owner, url)
}

/** A pending carry's row as the move it records. */
internal fun Local_move_pending.toMoved() = MovedChapter(from_owner, from_series, from_url, to_owner, to_series, to_url)
