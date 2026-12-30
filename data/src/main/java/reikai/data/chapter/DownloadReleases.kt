package reikai.data.chapter

import app.cash.sqldelight.Query
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import app.cash.sqldelight.coroutines.asFlow
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.combine
import reikai.data.readInChunks
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import java.util.concurrent.atomic.AtomicLong

data class DownloadOwner(val id: Long, val source: String, val title: String)

data class VerifiedLink(val sequence: Long, val from: String, val to: String)

/** Walk permitted local moves newest first. A rejection leaves a gap, even at the newest link. */
fun Iterable<VerifiedLink>.verifiedPredecessors(current: String, latest: Long): Set<String> = buildSet {
    var sequence = latest
    var address = current
    for (link in this@verifiedPredecessors) {
        if (link.sequence != sequence || link.to != address) break
        address = link.from
        if (address != current) add(address)
        sequence--
    }
}

data class DownloadClaim(val chapterId: Long, val root: String, val path: String, val verified: Boolean)

data class DownloadRelease(
    val owner: Long,
    val id: Long,
    val url: String,
    val name: String,
    val scanlator: String?,
    val unavailableAt: Long?,
    val aliases: List<String> = emptyList(),
    val claims: List<DownloadClaim> = emptyList(),
    val displaced: Boolean = false,
) {
    val paths: List<String> get() = claims.map { it.path }
}

/** A retained release still owns its files. The ordinary chapter lists intentionally omit it. */
@Inject
@SingleIn(AppScope::class)
class DownloadReleases(database: Database) {
    private val ledger = ReleaseLedger(database)
    private val queries = database.download_releaseQueries
    private val references = database.release_referenceQueries

    // A search or export may span a refresh. Watch the same tables for the lifetime of this database.
    private val novelRevision by lazy {
        val revision = AtomicLong()
        val listener = Query.Listener { revision.incrementAndGet() }
        queries.protectedNovelOwners(::DownloadOwner).addListener(listener)
        queries.reservedNovelAliases(emptyList(), ::Pair).addListener(listener)
        queries.downloadRelinks(emptyList(), false).addListener(listener)
        revision
    }

    fun novelVersion(): Long = novelRevision.get()

    // Rows sharing a title can be read one at a time. Index only the original paths that
    // recovery deliberately separated, and rebuild only when the journal changes.
    private val separated = queries.separatedDownloads { manga, owner, path ->
        Triple(if (manga != null) StoredType.MANGA else StoredType.NOVELS, owner, checkNotNull(path))
    }
    private val pathRevision = AtomicLong()

    @Volatile
    private var paths: Pair<Long, Map<StoredType, Map<Long, List<String>>>>? = null

    init {
        separated.addListener(Query.Listener { pathRevision.incrementAndGet() })
    }

    suspend fun separatedPaths(type: StoredType): Map<Long, List<String>> {
        val version = pathRevision.get()
        val saved = paths?.takeIf { it.first == version }?.second
        val index = saved ?: separated.awaitAsList().groupBy { it.first }.mapValues { (_, rows) ->
            rows.groupBy({ it.second }, { it.third })
        }.also { paths = version to it }
        return index[type].orEmpty()
    }

    // An alias edit or forgetting an undo record can reserve a name without changing a chapter.
    fun watchOwners(type: StoredType) = combine(
        when (type) {
            StoredType.MANGA -> queries.protectedMangaOwners(::manga)
            StoredType.NOVELS -> queries.protectedNovelOwners(::DownloadOwner)
        }.asFlow(),
        when (type) {
            StoredType.MANGA -> queries.reservedMangaAliases(emptyList(), ::Pair)
            StoredType.NOVELS -> queries.reservedNovelAliases(emptyList(), ::Pair)
        }.asFlow(),
        queries.downloadRelinks(emptyList(), type == StoredType.MANGA).asFlow(),
    ) { _, _, _ -> Unit }

    suspend fun owner(type: StoredType, id: Long): DownloadOwner? = when (type) {
        StoredType.MANGA -> queries.mangaOwner(id, ::manga)
        StoredType.NOVELS -> queries.novelOwner(id, ::DownloadOwner)
    }.awaitAsOneOrNull()

    suspend fun owners(type: StoredType, protectedOnly: Boolean): List<DownloadOwner> = when (type) {
        StoredType.MANGA -> if (protectedOnly) queries.protectedMangaOwners(::manga) else queries.mangaOwners(::manga)
        StoredType.NOVELS -> if (protectedOnly) {
            queries.protectedNovelOwners(::DownloadOwner)
        } else {
            queries.novelOwners(::DownloadOwner)
        }
    }.awaitAsList()

    suspend fun targets(type: StoredType, owner: Long, ids: Collection<Long>) = readInChunks(ids) { batch ->
        when (type) {
            StoredType.MANGA -> queries.mangaTargets(batch, owner, ::mangaRelease)
            StoredType.NOVELS -> queries.novelTargets(batch, owner, ::release)
        }.awaitAsList()
    }

    suspend fun verifiedMove(type: StoredType, owner: DownloadOwner, id: Long, from: String, to: String): Boolean {
        val links = queries.verifiedDownloadMoves(
            id,
            owner.id,
            owner.source,
            type == StoredType.MANGA,
            to,
        ).awaitAsList()
        val latest = links.firstOrNull()?.latest ?: return false
        return from in links.map { VerifiedLink(it.sequence, it.old_address, it.new_address) }
            .verifiedPredecessors(to, latest)
    }

    suspend fun claimPaths(type: StoredType): List<Pair<Long, String>> = when (type) {
        StoredType.MANGA -> queries.mangaClaimPaths(::Pair)
        StoredType.NOVELS -> queries.novelClaimPaths(::Pair)
    }.awaitAsList()

    /** Resolve aliases for retained and claimed releases only, even in a very long series. */
    suspend fun reserved(
        type: StoredType,
        owners: Collection<Long>,
    ): List<DownloadRelease> = readInChunks(owners) { batch ->
        val claims = claims(type, batch)
        val retained = when (type) {
            StoredType.MANGA -> queries.reservedMangaDownloads(batch, ::mangaRelease)
            StoredType.NOVELS -> queries.reservedNovelDownloads(batch, ::release)
        }.awaitAsList()
        val rows = retained.toMutableList()
        if (claims.isNotEmpty()) {
            val active = claims.keys - retained.map { it.id }.toSet()
            rows += readInChunks(active) { ids ->
                when (type) {
                    StoredType.MANGA -> queries.mangaClaimsById(ids, ::mangaRelease)
                    StoredType.NOVELS -> queries.novelClaimsById(ids, ::release)
                }.awaitAsList()
            }
        }
        val aliases = readInChunks(rows.map { it.id }) { ids ->
            when (type) {
                StoredType.MANGA -> queries.reservedMangaAliases(ids, ::Pair)
                StoredType.NOVELS -> queries.reservedNovelAliases(ids, ::Pair)
            }.awaitAsList()
        }.groupBy({ it.first }, { it.second })
        attach(type, batch, rows, aliases, claims).filterNot { it.displaced }
    }

    private suspend fun claims(type: StoredType, batch: List<Long>) = when (type) {
        StoredType.MANGA -> queries.mangaClaims(batch, ::claim)
        StoredType.NOVELS -> queries.novelClaims(batch, ::claim)
    }.awaitAsList().groupBy { it.chapterId }

    suspend fun all(type: StoredType, owners: Collection<Long>): List<DownloadRelease> = readInChunks(owners) { batch ->
        val aliases = when (type) {
            StoredType.MANGA -> references.mangaAliases(batch, ::Pair)
            StoredType.NOVELS -> references.novelAliases(batch, ::Pair)
        }.awaitAsList().groupBy({ it.first }, { it.second })
        val claims = claims(type, batch)
        val rows = when (type) {
            StoredType.MANGA -> queries.mangaDownloads(batch, ::mangaRelease)
            StoredType.NOVELS -> queries.novelDownloads(batch, ::release)
        }.awaitAsList()
        val live = rows.filter { it.unavailableAt == null }.associateBy { it.owner to it.url }
        val own = rows.associate { row ->
            // As reservedMangaAliases: a former link another listed chapter has now belongs to that chapter.
            row.id to aliases[row.id].orEmpty().filter { (live[row.owner to it]?.id ?: row.id) == row.id }
        }
        attach(type, batch, rows, own, claims)
    }

    // An empty target parked solely to undo a manual link owns no download. Neither an
    // address match nor the absence of a claim is sufficient evidence of that on its own.
    private suspend fun attach(
        type: StoredType,
        owners: List<Long>,
        rows: List<DownloadRelease>,
        aliases: Map<Long, List<String>>,
        claims: Map<Long, List<DownloadClaim>>,
    ): List<DownloadRelease> {
        val displaced = if (rows.any { it.unavailableAt != null && it.id !in claims }) {
            ledger.placeholders(type, owners)
        } else {
            emptySet()
        }
        return rows.map { row ->
            row.copy(
                aliases = aliases[row.id].orEmpty(),
                claims = claims[row.id].orEmpty(),
                displaced = row.id in displaced && row.id !in claims,
            )
        }
    }

    private fun manga(id: Long, source: Long, title: String) = DownloadOwner(id, source.toString(), title)

    private fun claim(id: Long, root: String, path: String, verified: Long) = DownloadClaim(
        id,
        root,
        path,
        verified == 1L,
    )

    // Match ChapterRepositoryImpl's display credit. Missing manga labels are stored as an empty string.
    private fun mangaRelease(owner: Long, id: Long, url: String, name: String, scanlator: String?, gone: Long?) =
        DownloadRelease(owner, id, url, name, scanlator?.ifBlank { null }, gone)

    private fun release(owner: Long, id: Long, url: String, name: String, scanlator: String?, gone: Long?) =
        DownloadRelease(owner, id, url, name, scanlator, gone)
}
