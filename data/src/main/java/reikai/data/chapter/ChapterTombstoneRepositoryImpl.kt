package reikai.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.backup.ReleaseDecision
import reikai.domain.backup.ReleaseLabel
import reikai.domain.chapter.ChapterTombstone
import reikai.domain.chapter.ChapterTombstoneRepository
import reikai.domain.chapter.Revival
import reikai.domain.chapter.TombstoneSession
import reikai.domain.library.StoredType
import reikai.domain.readinglog.isLoggableSession
import tachiyomi.core.common.util.lang.toLong
import tachiyomi.data.Database
import tachiyomi.data.JsonStringListColumnAdapter
import kotlin.time.Clock
import kotlin.time.Instant

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class ChapterTombstoneRepositoryImpl(
    private val database: Database,
) : ChapterTombstoneRepository {

    private val queries = database.chapter_tombstoneQueries

    override suspend fun byOwner(type: StoredType, ownerId: Long): List<String> = when (type) {
        StoredType.NOVELS -> queries.novelByOwner(ownerId)
        else -> queries.mangaByOwner(ownerId)
    }.awaitAsList()

    override suspend fun getByOwners(type: StoredType, ownerIds: List<Long>): Map<Long, List<ChapterTombstone>> {
        if (ownerIds.isEmpty()) return emptyMap()
        val sessions = HashMap<Pair<Long, String>, MutableList<TombstoneSession>>()
        val session = { owner: Long, url: String, endedAt: Long, duration: Long ->
            sessions.getOrPut(owner to url) { mutableListOf() } += TombstoneSession(endedAt, duration)
        }
        if (type == StoredType.NOVELS) {
            queries.novelSessionsOfOwners(ownerIds, session).awaitAsList()
        } else {
            queries.mangaSessionsOfOwners(ownerIds, session).awaitAsList()
        }
        fun decision(value: String?, origin: String?, revision: Long?): ReleaseDecision? {
            if (origin == null || revision == null) return null
            return ReleaseDecision("coverage", value == null, value, origin, revision)
        }
        val flags = if (type == StoredType.NOVELS) {
            queries.novelFlagsOfOwners(ownerIds, ::flag)
        } else {
            queries.mangaFlagsOfOwners(ownerIds, ::flag)
        }.awaitAsList().groupBy({ it.first }, { it.second })
        val changed = database.tombstoneEdits(type, ownerIds)
        val labels = if (type == StoredType.NOVELS) {
            queries.novelLabelsOfOwners(ownerIds, ::label)
        } else {
            queries.mangaLabelsOfOwners(ownerIds, ::label)
        }.awaitAsList().toMap()
        val rows = if (type == StoredType.NOVELS) {
            queries.novelOfOwners(ownerIds) {
                    owner,
                    url,
                    read,
                    bookmark,
                    progress,
                    words,
                    listened,
                    fetch,
                    readAt,
                    time,
                    removedAt,
                    value,
                    origin,
                    revision,
                    releaseKey,
                ->
                owner to ChapterTombstone(
                    url, read != 0L, bookmark != 0L, progress, words, listened,
                    Instant.fromEpochMilliseconds(fetch), readAt?.let(Instant::fromEpochMilliseconds), time,
                    sessions[owner to url].orEmpty(), removedAt, decision(value, origin, revision),
                    releaseKey = releaseKey,
                )
            }
        } else {
            queries.mangaOfOwners(ownerIds) {
                    owner,
                    url,
                    read,
                    bookmark,
                    page,
                    pages,
                    fetch,
                    readAt,
                    time,
                    removedAt,
                    value,
                    origin,
                    revision,
                    releaseKey,
                ->
                owner to ChapterTombstone(
                    url, read != 0L, bookmark != 0L, page, pages, null,
                    Instant.fromEpochMilliseconds(fetch), readAt?.let(Instant::fromEpochMilliseconds), time,
                    sessions[owner to url].orEmpty(), removedAt, decision(value, origin, revision),
                    releaseKey = releaseKey,
                )
            }
        }.awaitAsList()
        return rows.groupBy({ it.first }) { (owner, row) ->
            val saved = row.copy(
                edits = changed[owner to row.url].orEmpty(),
                label = labels[owner to row.url],
            )
            val edits = flags[owner to saved.url].orEmpty()
            val reading = edits.firstOrNull { it.first.field == "read" }
            val bookmark = edits.firstOrNull { it.first.field == "bookmark" }
            if (edits.isEmpty()) {
                saved
            } else {
                saved.copy(
                    read = reading?.let { it.first.value == "1" } ?: saved.read,
                    bookmark = bookmark?.let { it.first.value == "1" } ?: saved.bookmark,
                    progress = if (reading?.first?.value == "0") reading.second else saved.progress,
                    flags = edits.map { it.first },
                )
            }
        }
    }

    private fun label(
        owner: Long,
        url: String,
        name: String?,
        number: Double?,
        volume: String?,
        exact: String?,
        language: String?,
        credit: String?,
    ) = (owner to url) to ReleaseLabel(
        checkNotNull(name),
        checkNotNull(number),
        volume,
        exact,
        language,
        JsonStringListColumnAdapter.decode(checkNotNull(credit)),
    )

    private fun flag(
        owner: Long,
        url: String,
        field: String,
        value: String,
        origin: String,
        revision: Long,
        progress: Long,
    ) = (owner to url) to (ReleaseDecision(field, false, value, origin, revision) to progress)

    override suspend fun <T> capturing(
        type: StoredType,
        ownerId: Long,
        removedIds: List<Long>,
        revivals: List<Revival>,
        write: suspend () -> T,
    ): T = database.transactionWithResult {
        if (removedIds.isNotEmpty()) {
            val now = Clock.System.now().toEpochMilliseconds()
            if (type == StoredType.NOVELS) {
                queries.captureNovel(now, removedIds)
                queries.captureNovelKey(removedIds)
                database.release_referenceQueries.parkNovelImports(removedIds)
                queries.captureNovelSessions(removedIds)
                queries.captureNovelCoverage(removedIds)
                queries.captureNovelFlags(removedIds)
                queries.captureNovelEdits(removedIds)
            } else {
                queries.captureManga(now, removedIds)
                queries.captureMangaKey(removedIds)
                database.release_referenceQueries.parkMangaImports(removedIds)
                queries.captureMangaSessions(removedIds)
                queries.captureMangaCoverage(removedIds)
                queries.captureMangaFlags(removedIds)
                queries.captureMangaEdits(removedIds)
            }
        }
        val result = write()
        revivals.forEach { apply(type, ownerId, it.url, it.tombstoneUrl) }
        result
    }

    override suspend fun move(type: StoredType, fromOwner: Long, fromUrl: String, toOwner: Long, toUrl: String) {
        if (fromOwner == toOwner && fromUrl == toUrl) return
        if (type == StoredType.NOVELS) {
            queries.moveNovel(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveNovelKey(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveNovelSessions(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveNovelCoverage(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveNovelFlags(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveNovelEdits(toOwner, toUrl, fromOwner, fromUrl)
        } else {
            queries.moveManga(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveMangaKey(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveMangaSessions(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveMangaCoverage(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveMangaFlags(toOwner, toUrl, fromOwner, fromUrl)
            queries.moveMangaEdits(toOwner, toUrl, fromOwner, fromUrl)
        }
        consume(type, fromOwner, fromUrl)
    }

    override suspend fun settle(type: StoredType, ownerId: Long, urls: Collection<String>) {
        if (urls.isEmpty()) return
        val settled = if (type == StoredType.NOVELS) {
            queries.novelSettled(ownerId, urls)
        } else {
            queries.mangaSettled(ownerId, urls)
        }
        settled.awaitAsList().forEach { apply(type, ownerId, it, it) }
    }

    // One transaction: a tombstone dropped without its sessions would hand them to the next chapter at its url.
    override suspend fun forget(type: StoredType, ownerId: Long, urlPrefixes: List<String>, urls: List<String>) {
        database.transaction {
            urlPrefixes.forEach { prefix ->
                if (type == StoredType.NOVELS) {
                    queries.forgetNovel(ownerId, prefix)
                    queries.forgetNovelSessions(ownerId, prefix)
                } else {
                    queries.forgetManga(ownerId, prefix)
                    queries.forgetMangaSessions(ownerId, prefix)
                }
            }
            urls.forEach { consume(type, ownerId, it) }
        }
    }

    override suspend fun restore(
        type: StoredType,
        ownerId: Long,
        tombstones: List<ChapterTombstone>,
        chapterUrls: Collection<String>,
    ) {
        database.transaction {
            tombstones.forEach { fold(type, ownerId, it) }
            settle(type, ownerId, tombstones.map { it.url } + chapterUrls)
        }
    }

    private suspend fun fold(type: StoredType, ownerId: Long, tombstone: ChapterTombstone) = with(tombstone) {
        val fetch = dateFetch.toEpochMilliseconds()
        // From a file, so held to the reading log's own check, as every other restored session is.
        val sessions = sessions.filter { isLoggableSession(Instant.fromEpochMilliseconds(it.endedAt), it.duration) }
        val readAt = historyReadAt?.toEpochMilliseconds()
        if (type == StoredType.NOVELS) {
            queries.foldNovel(
                ownerId, url, read.toLong(), bookmark.toLong(), progress, length, listenedMs, fetch,
                readAt, historyDuration, removedAt,
            )
            releaseKey?.let {
                val credit = label?.groups?.let(JsonStringListColumnAdapter::encode)
                queries.foldNovelKey(
                    ownerId, url, it, label?.name, label?.sourceNumber, label?.volume, label?.number, label?.language,
                    credit,
                )
                label?.let { label ->
                    queries.fillNovelLabel(
                        label.name, label.sourceNumber, label.volume, label.number, label.language, credit,
                        ownerId, url, it,
                    )
                }
            }
            sessions.forEach { queries.foldNovelSession(ownerId, url, it.endedAt, it.duration) }
            coverage?.let { queries.foldNovelCoverage(ownerId, url, it.value, it.origin, it.revision) }
            flags.forEach {
                queries.foldNovelFlag(ownerId, url, it.field, checkNotNull(it.value), it.origin, it.revision, progress)
            }
            edits.forEach {
                queries.foldNovelEdit(ownerId, url, it.field, it.cleared.toLong(), it.value, it.origin, it.revision)
            }
        } else {
            queries.foldManga(
                ownerId, url, read.toLong(), bookmark.toLong(), progress, length ?: 0L, fetch, readAt,
                historyDuration, removedAt,
            )
            releaseKey?.let {
                val credit = label?.groups?.let(JsonStringListColumnAdapter::encode)
                queries.foldMangaKey(
                    ownerId, url, it, label?.name, label?.sourceNumber, label?.volume, label?.number, label?.language,
                    credit,
                )
                label?.let { label ->
                    queries.fillMangaLabel(
                        label.name, label.sourceNumber, label.volume, label.number, label.language, credit,
                        ownerId, url, it,
                    )
                }
            }
            sessions.forEach { queries.foldMangaSession(ownerId, url, it.endedAt, it.duration) }
            coverage?.let { queries.foldMangaCoverage(ownerId, url, it.value, it.origin, it.revision) }
            flags.forEach {
                queries.foldMangaFlag(ownerId, url, it.field, checkNotNull(it.value), it.origin, it.revision, progress)
            }
            edits.forEach {
                queries.foldMangaEdit(ownerId, url, it.field, it.cleared.toLong(), it.value, it.origin, it.revision)
            }
        }
    }

    /** The tombstone at [tombstoneUrl] onto the row at [url], then gone. */
    private suspend fun apply(type: StoredType, ownerId: Long, url: String, tombstoneUrl: String) {
        // Replaying an old edit must not mint a local revision or end an enclosing restore.
        val pause = !queries.writerPaused().awaitAsOne()
        if (pause) database.release_referenceQueries.beginRestore()
        if (type == StoredType.NOVELS) {
            queries.applyNovelKey(url, ownerId, tombstoneUrl)
            queries.applyNovelFlags(url, ownerId, tombstoneUrl)
            queries.applyNovel(url, ownerId, tombstoneUrl)
            queries.applyNovelHistory(url, ownerId, tombstoneUrl)
            queries.applyNovelWords(url, ownerId, tombstoneUrl)
            queries.applyNovelSessions(url, ownerId, tombstoneUrl)
            queries.applyNovelCoverage(url, ownerId, tombstoneUrl)
            queries.applyNovelEdits(url, ownerId, tombstoneUrl)
            database.release_referenceQueries.resumeNovelImports(ownerId, tombstoneUrl)
        } else {
            queries.applyMangaKey(url, ownerId, tombstoneUrl)
            queries.applyMangaFlags(url, ownerId, tombstoneUrl)
            queries.applyManga(url, ownerId, tombstoneUrl)
            queries.applyMangaHistory(url, ownerId, tombstoneUrl)
            queries.applyMangaSessions(url, ownerId, tombstoneUrl)
            queries.applyMangaCoverage(url, ownerId, tombstoneUrl)
            queries.applyMangaEdits(url, ownerId, tombstoneUrl)
            database.release_referenceQueries.resumeMangaImports(ownerId, tombstoneUrl)
        }
        if (pause) database.release_referenceQueries.endRestore()
        consume(type, ownerId, tombstoneUrl)
    }

    private suspend fun consume(type: StoredType, ownerId: Long, url: String) {
        if (type == StoredType.NOVELS) {
            queries.consumeNovelSessions(ownerId, url)
            queries.consumeNovel(ownerId, url)
        } else {
            queries.consumeMangaSessions(ownerId, url)
            queries.consumeManga(ownerId, url)
        }
    }
}

/** When each removed file's number correction and copy mark was last set or cleared, by owner and address. */
internal suspend fun Database.tombstoneEdits(
    type: StoredType,
    owners: List<Long>,
): Map<Pair<Long, String>, List<ReleaseDecision>> {
    fun edit(
        owner: Long,
        url: String,
        field: String,
        cleared: Long,
        value: String?,
        origin: String,
        revision: Long,
    ) = (owner to url) to ReleaseDecision(field, cleared != 0L, value, origin, revision)
    return when (type) {
        StoredType.NOVELS -> chapter_tombstoneQueries.novelEditsOfOwners(owners, ::edit)
        StoredType.MANGA -> chapter_tombstoneQueries.mangaEditsOfOwners(owners, ::edit)
    }.awaitAsList().groupBy({ it.first }, { it.second })
}
