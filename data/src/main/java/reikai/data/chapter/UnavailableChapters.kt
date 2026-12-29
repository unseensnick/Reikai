package reikai.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.coroutines.asFlow
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import reikai.data.readInChunks
import reikai.domain.library.StoredType
import reikai.flow.settled
import tachiyomi.core.common.util.lang.pausedWhileUnsubscribed
import tachiyomi.data.Database
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

data class UnavailableChapter(
    val owner: Long,
    val id: Long,
    val title: String,
    val source: String,
    val name: String,
    val since: Long,
    val read: Boolean,
    val bookmark: Boolean,
    val progress: Long,
    val pageCount: Int = 0,
    val confirmed: Boolean = false,
    val downloaded: Boolean = false,
)

@Inject
class UnavailableChapters(database: Database) {
    private val queries = database.unavailable_chaptersQueries
    private val ledger = ReleaseLedger(database)

    /** Only Advanced passes null. A title that loses its last member must never show the entire library. */
    fun observe(type: StoredType, owners: List<Long>?): Flow<List<UnavailableChapter>> {
        if (owners != null && owners.isEmpty()) return flowOf(emptyList())
        val ids = owners?.distinct()
        val all = when (type) {
            StoredType.MANGA -> queries.allManga(::manga)
            StoredType.NOVELS -> queries.allNovels(::novel)
        }
        // One listener covers both tables even for a group spanning several batches of ids.
        return all.asFlow().pausedWhileUnsubscribed()
            .map { }
            .settled(150.milliseconds, 2.seconds)
            .conflate()
            .map {
                if (ids == null) return@map all.awaitAsList()
                readInChunks(ids) { batch ->
                    when (type) {
                        StoredType.MANGA -> queries.mangaForOwners(batch, ::manga)
                        StoredType.NOVELS -> queries.novelsForOwners(batch, ::novel)
                    }.awaitAsList()
                }
            }
            .map { rows ->
                val parked = ledger.placeholders(type, rows.map { it.owner }.distinct())
                if (parked.isEmpty()) rows else rows.filterNot { it.id in parked }
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)
    }

    private fun manga(
        owner: Long,
        id: Long,
        title: String,
        source: Long,
        name: String,
        since: Long?,
        read: Boolean,
        bookmark: Boolean,
        progress: Int,
        pageCount: Int,
        confirmed: Long,
        downloaded: Long,
    ) = UnavailableChapter(
        owner,
        id,
        title,
        source.toString(),
        name,
        checkNotNull(since),
        read,
        bookmark,
        progress.toLong(),
        pageCount,
        confirmed > 0,
        downloaded > 0,
    )

    private fun novel(
        owner: Long,
        id: Long,
        title: String,
        source: String,
        name: String,
        since: Long?,
        read: Boolean,
        bookmark: Boolean,
        progress: Long,
        confirmed: Long,
        downloaded: Long,
    ) = UnavailableChapter(
        owner, id, title, source, name, checkNotNull(since), read, bookmark, progress, 0,
        confirmed > 0, downloaded > 0,
    )
}
