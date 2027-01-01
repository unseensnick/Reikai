package reikai.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsList
import dev.zacsweers.metro.Inject
import reikai.data.chapter.ReleaseLedger
import reikai.data.readInChunks
import reikai.domain.backup.ReleaseActivity
import reikai.domain.backup.ReleaseDecision
import reikai.domain.backup.ReleaseInfo
import reikai.domain.backup.ReleaseLabel
import reikai.domain.backup.ReleaseSession
import reikai.domain.backup.RestoredChapterState
import reikai.domain.chapter.chapterGroups
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import kotlin.time.Instant

internal data class StoredRelease(
    val owner: Long,
    val id: Long,
    val url: String,
    val name: String,
    val state: RestoredChapterState,
    val number: Double,
    val info: ReleaseInfo,
    val groups: List<String>,
    val isPlaceholder: Boolean = false,
) {
    fun label() = ReleaseLabel(
        name,
        info.sourceNumber ?: number,
        info.volume,
        info.number,
        info.language,
        groups,
        info.sourceNumber != null,
    )
}

/** Chapter ids stay inside a transaction. Only the portable key crosses the backup boundary. */
@Inject
class ReleaseBackupStore(internal val database: Database) {
    private val queries = database.release_referenceQueries
    private val ledger = ReleaseLedger(database)

    suspend fun reservedAddresses(type: StoredType): List<Pair<String, String>> = database.transactionWithResult {
        val reserved = when (type) {
            StoredType.MANGA -> queries.reservedMangaAddresses(::Reserved)
            StoredType.NOVELS -> queries.reservedNovelAddresses(::Reserved)
        }.awaitAsList()
        val parked = ledger.placeholders(type, reserved.map { it.owner }.distinct())
        reserved.mapNotNull { if (it.id in parked) null else it.source to it.address }
    }

    private data class Reserved(val source: String, val address: String, val owner: Long, val id: Long)

    suspend fun soleUnavailable(type: StoredType): List<Triple<String, String, String>> = when (type) {
        StoredType.MANGA -> queries.soleUnavailableManga(::Triple)
        StoredType.NOVELS -> queries.soleUnavailableNovel(::Triple)
    }.awaitAsList()

    suspend fun snapshot(
        type: StoredType,
        ownerIds: List<Long>,
        withHistory: Boolean,
        write: suspend (Map<Long, Map<Long, ReleaseInfo>>, Map<Long, List<ReleaseActivity>>, Set<Long>) -> Unit,
    ) = database.transaction {
        val rows = rows(type, ownerIds, assignKeys = true)
        val parked = rows.mapNotNullTo(hashSetOf()) { if (it.isPlaceholder) it.id else null }
        write(rows.byOwner(), if (withHistory) activity(type, ownerIds, rows) else emptyMap(), parked)
    }

    private fun List<StoredRelease>.byOwner() = groupBy { it.owner }
        .mapValues { (_, rows) -> rows.associate { it.id to it.info } }

    suspend fun export(type: StoredType, ownerIds: List<Long>): Map<Long, Map<Long, ReleaseInfo>> =
        database.transactionWithResult { rows(type, ownerIds, assignKeys = true).byOwner() }

    suspend fun activity(type: StoredType, ownerIds: List<Long>): Map<Long, List<ReleaseActivity>> =
        database.transactionWithResult { activity(type, ownerIds, null) }

    private suspend fun activity(
        type: StoredType,
        ownerIds: List<Long>,
        snapshot: List<StoredRelease>?,
    ): Map<Long, List<ReleaseActivity>> {
        val history = history(type, ownerIds)
        val sessions = readInChunks(ownerIds) { ids ->
            fun session(id: Long, end: Long, ms: Long) = id to ReleaseSession(end, ms)
            when (type) {
                StoredType.MANGA -> queries.mangaSessions(ids, ::session)
                StoredType.NOVELS -> queries.novelSessions(ids, ::session)
            }.awaitAsList()
        }.groupBy({ it.first }, { it.second })
        if (history.isEmpty() && sessions.isEmpty()) return emptyMap()
        return (snapshot ?: rows(type, ownerIds, assignKeys = true)).mapNotNull { row ->
            val h = history[row.id]
            val log = sessions[row.id].orEmpty()
            if (h == null && log.isEmpty()) return@mapNotNull null
            row.owner to ReleaseActivity(
                row.info.key,
                row.url,
                h?.time?.toEpochMilliseconds(),
                h?.duration,
                h?.listened ?: 0L,
                log,
                row.info.unsafe,
                if (snapshot == null && !row.info.unsafe) row.label() else null,
            )
        }.groupBy({ it.first }, { it.second })
    }

    internal data class History(val time: Instant?, val duration: Long, val listened: Long)

    internal suspend fun history(type: StoredType, owners: List<Long>) = readInChunks(owners) { ids ->
        when (type) {
            StoredType.MANGA -> queries.mangaHistory(ids) { id, time, ms -> id to History(time, ms, 0L) }
            StoredType.NOVELS -> queries.novelHistory(ids) { id, time, ms, listened ->
                id to History(time, ms, listened ?: 0L)
            }
        }.awaitAsList()
    }.toMap()

    internal suspend fun rows(type: StoredType, owners: List<Long>, assignKeys: Boolean = false) =
        readInChunks(owners) { ids ->
            val manga = type == StoredType.MANGA
            if (assignKeys) {
                if (manga) queries.ensureMangaKeys(ids) else queries.ensureNovelKeys(ids)
            }
            val files = database.translation_file_bindingQueries.ownerFileBindings(ids, manga) { chapter, novel, url ->
                (chapter ?: checkNotNull(novel)) to url
            }.awaitAsList().toMap()
            val aliases = when (type) {
                StoredType.MANGA -> queries.mangaAliases(ids, ::Pair)
                StoredType.NOVELS -> queries.novelAliases(ids, ::Pair)
            }.awaitAsList().groupBy({ it.first }, { it.second })
            val decisions = when (type) {
                StoredType.MANGA -> queries.mangaDecisions(ids, ::decision)
                StoredType.NOVELS -> queries.novelDecisions(ids, ::decision)
            }.awaitAsList().groupBy({ it.first }, { it.second })
            val rows = when (type) {
                StoredType.MANGA -> queries.mangaReleases(ids) {
                        owner,
                        id,
                        url,
                        name,
                        gone,
                        read,
                        mark,
                        page,
                        number,
                        key,
                        volume,
                        exact,
                        language,
                        source,
                        corrected,
                        original,
                        marked,
                        group,
                        groups,
                        legacy,
                        raw,
                    ->
                    row(
                        owner, id, url, name, gone, RestoredChapterState(read, mark, page.toLong()), number, key,
                        volume, exact, language, source, corrected, original, marked, group,
                        chapterGroups(groups, legacy), raw,
                    )
                }
                StoredType.NOVELS -> queries.novelReleases(ids) {
                        owner,
                        id,
                        url,
                        name,
                        gone,
                        read,
                        mark,
                        progress,
                        number,
                        key,
                        volume,
                        exact,
                        language,
                        source,
                        corrected,
                        original,
                        marked,
                        group,
                        groups,
                        legacy,
                        raw,
                    ->
                    row(
                        owner, id, url, name, gone, RestoredChapterState(read, mark, progress), number, key,
                        volume, exact, language, source, corrected, original, marked, group,
                        chapterGroups(groups, legacy), raw,
                    )
                }
            }.awaitAsList()
            // An empty target kept for Undo has no claim on the repaired release's live address.
            val removed = rows.mapNotNull { if (it.info.unavailableAt != null) it.owner else null }.distinct()
            val parked = ledger.placeholders(type, removed)
            val disputed = hashSetOf<Pair<Long, String>>()
            rows.forEach { row ->
                if (row.info.unavailableAt != null && row.id !in parked) disputed += row.owner to row.url
                aliases[row.id]?.forEach { disputed += row.owner to it }
            }
            if (disputed.isEmpty() && decisions.isEmpty() && parked.isEmpty() && files.isEmpty()) {
                return@readInChunks rows
            }
            rows.map { row ->
                val edits = decisions[row.id].orEmpty()
                val former = aliases[row.id].orEmpty()
                if (row.id in parked) return@map row.copy(isPlaceholder = true)
                val unsafe = row.owner to row.url in disputed
                val file = files[row.id]
                if (!unsafe && former.isEmpty() && edits.isEmpty() && file == null) return@map row
                val copy = edits.firstOrNull { it.field == "copy" && !it.cleared }
                val info = row.info.copy(
                    aliases = former,
                    fileAddress = file,
                    decisions = edits,
                    unsafe = unsafe,
                    copyMark = if (row.info.unavailableAt == null) {
                        row.info.copyMark
                    } else {
                        copy?.let {
                            if (it.value == null) 0L else it.value?.toLongOrNull()
                        }
                    },
                )
                row.copy(info = info)
            }
        }

    private fun row(
        owner: Long,
        id: Long,
        url: String,
        name: String,
        gone: Long?,
        state: RestoredChapterState,
        number: Double,
        key: String?,
        volume: String?,
        exact: String?,
        language: String?,
        source: Double?,
        corrected: Double?,
        original: Double?,
        marked: String?,
        group: Long?,
        groups: List<String>,
        raw: Double?,
    ) = StoredRelease(
        owner,
        id,
        url,
        name,
        state,
        number,
        ReleaseInfo(
            key = key.orEmpty(),
            unavailableAt = gone,
            volume = volume,
            number = exact,
            language = language,
            sourceNumber = if (gone != null) source else original.takeIf { corrected != null },
            copyMark = if (marked == null) null else group ?: 0L,
            rawNumber = raw,
        ),
        groups,
    )

    private fun decision(id: Long, field: String, cleared: Long, value: String?, origin: String, revision: Long) =
        id to ReleaseDecision(field, cleared != 0L, value, origin, revision)
}
