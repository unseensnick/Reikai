package reikai.domain.chapter

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.model.Download
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import reikai.data.chapter.ChapterFiles
import reikai.data.chapter.DownloadRelease
import reikai.data.chapter.FileBinding
import reikai.data.chapter.ReleaseLedger
import reikai.data.chapter.ReleaseRow
import reikai.data.chapter.ReleaseTransfers
import reikai.domain.download.ChapterFileGuard
import reikai.domain.download.DownloadIndexRules
import reikai.domain.download.DownloadOwnership
import reikai.domain.download.downloadBase
import reikai.domain.download.downloadForms
import reikai.domain.download.withChapterFiles
import reikai.domain.library.StoredType
import reikai.novel.download.NovelDownload
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadManager
import reikai.storage.IN_FLIGHT_SUFFIX
import tachiyomi.data.Chapter_file_claim
import tachiyomi.domain.storage.service.StorageManager

data class OfflineRelease(
    val files: ChapterFiles,
    val path: String,
    val proof: String,
    val type: StoredType,
    val name: String,
    val progress: Long,
)

data class VerifiedDownload(val root: String, val path: String, val proof: String)

class ReleaseFiles(
    private val context: Context,
    private val root: UniFile?,
    private val type: StoredType,
    private val guard: ChapterFileGuard,
    private val releases: Map<Long, DownloadRelease>,
    private val entries: Map<String, UniFile>?,
    private val transfers: ReleaseTransfers,
    /** Each stand-in by id, with the waiting chapter it is listed in place of. */
    private val standIns: Map<Long, Long> = emptyMap(),
    private val canPark: (ReleaseRow) -> Boolean = { false },
) {
    private val storage get() = ChapterFiles(context, checkNotNull(root))
    internal val rootId get() = checkNotNull(root).uri.toString()
    private var index: DownloadOwnership? = null

    /** Whether the title's folder could be listed. Without it nothing says what a chapter has on disk. */
    val readable get() = entries != null
    private val unfinished = entries?.keys.orEmpty().mapNotNullTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) {
        DownloadIndexRules.unfinishedBase(it)
    }

    private suspend fun ownership(owner: Long): DownloadOwnership = index ?: checkNotNull(
        guard.ownership(type, owner, releases, checkNotNull(entries).values, ::names),
    ).also { index = it }

    /** The names a file of [release] may have. One a waiting chapter shares with its stand-in is the waiting one's. */
    private fun names(release: DownloadRelease): Set<String> {
        val own = guard.names(type, release)
        val first = standIns[release.id]?.let(releases::get)?.takeIf { it.unavailableAt != null } ?: return own
        return own - guard.names(type, first) - names(first)
    }

    private fun matches(release: DownloadRelease): List<UniFile> {
        val listed = checkNotNull(entries)
        val names = names(release)
        check(
            names.none {
                it in unfinished ||
                    (it in listed && DownloadIndexRules.unfinishedBase(it) != null)
            },
        )
        return names.mapNotNull { listed[it] }.distinctBy { it.name }
    }

    private suspend fun parkFailedPartial(row: ReleaseRow, release: DownloadRelease, next: String) {
        if (unfinished.isEmpty()) return
        val names = guard.names(type, release.copy(aliases = emptyList()))
        val base = names.singleOrNull { it in unfinished } ?: return
        if (!canPark(row)) return
        val name = base + IN_FLIGHT_SUFFIX
        val listed = checkNotNull(entries)
        val partial = listed.getValue(name)
        check(partial.name == name && release.claims.isEmpty())
        check(partial.isDirectory == (type == StoredType.MANGA))
        check(listed.keys.none { it != name && DownloadIndexRules.unfinishedBase(it).equals(base, true) })
        check(guard.names(type, release.copy(url = next)).none { it != base && it in unfinished })
        val owners = ownership(row.owner)
        // The partial itself could be another chapter's actual name. Never touch shared legacy names.
        check(!owners.reservedByOther(row.id, name, null))
        // A download saved again keeps its finished copy beside the partial
        check(type.downloadForms(base).all { owners.destinationFree(row.id, it) || owners.exclusive(row.id, it) })
        val folder = checkNotNull(partial.parentFile)
        val path = listOf(checkNotNull(folder.parentFile?.name), checkNotNull(folder.name), name).joinToString("/")
        storage.parkPartial(path, row.id)
        unfinished.remove(base)
    }

    /**
     * Only a successfully enumerated parent can prove absence. A filename alone never overrides a claim. A
     * chapter [leaving] the list sets its failed partial download aside, as one moving to a new link does, and as one
     * that left while the download was still queued does later.
     */
    suspend fun locate(row: ReleaseRow, returningAt: String? = null, leaving: Boolean = false): VerifiedDownload? {
        val release = releases.getValue(row.id)
        check(release.owner == row.owner && release.url == row.url && release.unavailableAt == row.since)
        if (leaving || row.since != null || (returningAt != null && returningAt != row.url)) {
            parkFailedPartial(row, release, returningAt ?: row.url)
        }
        val matches = matches(release)
        if (matches.isEmpty()) {
            if (release.claims.isNotEmpty()) {
                // Refresh may reactivate a retained row without touching bytes left in another root.
                // Deletion, undo and manual review still require a verified claim in the current root.
                val claim = release.claims.single()
                check(returningAt != null && row.since != null && row.pending == 0L)
                check(claim.verified && claim.root != rootId)
                if (returningAt != row.url) check(matches(release.copy(url = returningAt)).isEmpty())
            }
            return null
        }
        val file = if (matches.size == 1) {
            matches.single()
        } else {
            val owners = ownership(row.owner)
            matches.single { owners.exclusive(row.id, checkNotNull(it.name)) }
        }
        val name = checkNotNull(file.name)
        check(ownership(row.owner).exclusive(row.id, name))
        val folder = checkNotNull(file.parentFile)
        val path = listOf(checkNotNull(folder.parentFile?.name), checkNotNull(folder.name), name).joinToString("/")
        val proof = storage.proof(path)
        if (release.claims.isNotEmpty()) {
            val claim = transfers.claims(checkNotNull(row.recovery)).single()
            check(
                claim.verified == 1L && claim.storage_root == rootId && claim.relative_path == path &&
                    claim.proof == proof,
            )
        }
        return VerifiedDownload(rootId, path, proof)
    }

    /** A matching legacy name is harmless only when it is the original release's verified file. */
    suspend fun ensureEmpty(target: ReleaseRow, original: VerifiedDownload?) {
        val release = releases.getValue(target.id)
        check(target.since == null && target.owner == release.owner && target.url == release.url)
        check(release.unavailableAt == null && release.claims.isEmpty())
        val files = matches(release)
        if (files.isEmpty()) return
        val file = checkNotNull(files.singleOrNull())
        val saved = checkNotNull(original)
        val name = checkNotNull(file.name)
        check(saved.root == checkNotNull(root).uri.toString() && saved.path.substringAfterLast('/') == name)
        val owner = checkNotNull(
            releases.values.singleOrNull { candidate ->
                val claim = candidate.claims.singleOrNull()
                claim != null && claim.verified && claim.root == saved.root && claim.path == saved.path
            },
        )
        check(owner.id != target.id && ownership(target.owner).exclusive(owner.id, name))
        check(storage.proof(saved.path) == saved.proof)
    }

    suspend fun destination(
        row: ReleaseRow,
        next: String,
        saved: VerifiedDownload,
        displacing: Long? = null,
        forgetting: Set<Long> = emptySet(),
    ): FileBinding? {
        val current = releases.getValue(row.id)
        if (displacing != null) check(releases.getValue(displacing).url == next)
        val owners = if (forgetting.isEmpty()) {
            ownership(row.owner)
        } else {
            checkNotNull(
                guard.ownership(type, row.owner, releases - forgetting, checkNotNull(entries).values, ::names),
            )
        }
        val target = current.copy(url = next, name = displacing?.let { releases.getValue(it).name } ?: current.name)
        val source = saved.path.substringAfterLast('/')
        val sourceBase = type.downloadBase(source)
        // An unchanged address may still need a move. Releasing a claim would let a live sibling
        // read the shared legacy file, even if that sibling has its own hashed copy.
        // Nor does the chapter look for it under a name another link gave it, which the chapter listed there would.
        val own = guard.names(type, current.copy(aliases = emptyList(), claims = emptyList()))
        val preferred = if (current == target && source in own) sourceBase else guard.primary(type, target)
        val base = if (type.downloadForms(preferred).any { owners.reservedByOther(row.id, it, displacing) }) {
            guard.hashed(type, target)
        } else {
            preferred
        }
        val name = if (source != sourceBase) "$base.cbz" else base
        val path = saved.path.substringBeforeLast('/') + "/" + name
        val keeping = ChapterFiles.pathKey(saved.path) == ChapterFiles.pathKey(path)
        for (form in type.downloadForms(base)) {
            check(form !in unfinished)
            if (keeping && form == name) {
                check(!owners.reservedByOther(row.id, form, displacing))
            } else {
                check(owners.destinationFree(row.id, form, displacing))
            }
        }
        return if (keeping) null else FileBinding(saved.root, saved.path, path, saved.proof)
    }

    internal suspend fun requireVacant(path: String) {
        val base = type.downloadBase(path)
        val owners = ownership(releases.values.first().owner)
        check(type.downloadForms(base).all { it !in unfinished && owners.vacant(it) })
    }
}

@Inject
class RecoveryDownloads(
    private val context: Context,
    private val storage: StorageManager,
    private val guard: ChapterFileGuard,
    private val ledger: ReleaseLedger,
    private val transfers: ReleaseTransfers,
    private val settings: RecoveryPreferences,
    private val manga: () -> DownloadManager,
    private val novels: () -> NovelDownloadManager,
    private val mangaIndex: () -> DownloadCache,
    private val novelIndex: () -> NovelDownloadCache,
) {
    private fun root(type: StoredType) = when (type) {
        StoredType.MANGA -> storage.getDownloadsDirectory()
        StoredType.NOVELS -> storage.getNovelDownloadsDirectory()
    }

    internal suspend fun <T> withOwnerFiles(type: StoredType, owner: Long, block: suspend () -> T): T {
        val expected = checkNotNull(guard.owner(type, owner))
        return withChapterFiles(type, guard.titleFolder(expected.title)) {
            check(expected == guard.owner(type, owner))
            block()
        }
    }

    suspend fun awaitReady(type: StoredType) {
        when (type) {
            StoredType.MANGA -> manga().awaitQueueRestored()
            StoredType.NOVELS -> novels().awaitQueueRestored()
        }
    }

    // Failed jobs no longer own a writer. Both engines recheck the live release before retrying.
    fun ready(type: StoredType, id: Long): Boolean = when (type) {
        StoredType.MANGA -> manga().let {
            it.isQueueRestored && it.getQueuedDownloadOrNull(id)?.status.let { state ->
                state == null || state == Download.State.ERROR
            }
        }
        StoredType.NOVELS -> novels().let {
            it.isQueueRestored &&
                it.queueState.value.none { job -> job.chapterId == id && job.state != NovelDownload.State.ERROR }
        }
    }

    /** An unfinished download blocks its own chapter in [ReleaseFiles], never the others of the title. */
    suspend fun scan(type: StoredType, owner: Long): ReleaseFiles {
        val root = root(type)
        val releases = guard.owners(type, owner).associateBy { it.id }
        // A claim in a former root must block its own release, not unrelated rows in the title.
        val listed = guard.listing(type, owner, emptyList(), strict = false)
        val files = listed?.associateByTo(sortedMapOf(String.CASE_INSENSITIVE_ORDER)) {
            checkNotNull(it.name)
        }
        check(root?.uri == root(type)?.uri)
        val standIns = settings.held(type, owner).associate { it.standIn to it.id }
        return ReleaseFiles(context, root, type, guard, releases, files, transfers, standIns) { row ->
            if (root?.uri != root(type)?.uri) return@ReleaseFiles false
            // A novel chapter is written under the folder lock held here, so a partial is no write in progress
            if (type == StoredType.NOVELS) return@ReleaseFiles ready(type, row.id)
            val manager = manga()
            if (!manager.isQueueRestored || manager.isWriting(row.id)) return@ReleaseFiles false
            // A cancelled or cleared attempt no longer has a queue row. A remaining job must match in full.
            val job = manager.getQueuedDownloadOrNull(row.id) ?: return@ReleaseFiles true
            job.status == Download.State.ERROR && job.chapter.id == row.id && job.chapter.url == row.url &&
                job.chapter.name == row.name && job.chapter.mangaId == owner &&
                job.chapter.scanlator == releases[row.id]?.scanlator && job.manga.id == owner &&
                job.manga.source.toString() == row.source && job.manga.title == row.title
        }
    }

    /** Called by explicit review only. A new root is never evidence that the old copy was deleted. */
    internal suspend fun reconcileClaim(type: StoredType, row: ReleaseRow, claim: Chapter_file_claim): Boolean {
        val id = row.recovery ?: return false
        if (row.since == null || row.pending != 0L || claim.verified != 1L || claim.recovery_id != id) return false
        val directory = root(type) ?: return false
        val rootId = directory.uri.toString()
        val disk = ChapterFiles(context, directory)
        val path = claim.relative_path
        val listing = guard.listing(type, row.owner, emptyList(), strict = false) ?: return false
        val moved = claim.storage_root != rootId
        if (moved) {
            // Only the same bytes in the same folder can follow a storage move.
            val file = disk.verified(path, claim.proof)
            if (listing.none { it.uri == file.uri }) return false
        } else if (!disk.missing(path, claim.proof)) {
            return disk.restoreRetired(path, claim.proof)
        } else {
            val release = guard.owners(type, row.owner).single { it.id == row.id }
            val names = guard.names(type, release).toSortedSet(String.CASE_INSENSITIVE_ORDER)
            if (listing.any { file ->
                    val name = checkNotNull(file.name)
                    name in names || DownloadIndexRules.unfinishedBase(name)?.let { it in names } == true
                }
            ) {
                return false
            }
        }
        check(root(type)?.uri == directory.uri)
        ledger.atomic {
            check(ledger.rows(type, row.owner).single { it.id == row.id } == row && ready(type, row.id))
            check(transfers.claims(id).single() == claim)
            transfers.release(claim)
            if (moved) transfers.protect(id, rootId, path, claim.proof)
        }
        reindex(type)
        return true
    }

    fun files(type: StoredType, expected: String): ChapterFiles {
        val root = checkNotNull(root(type))
        check(root.uri.toString() == expected)
        return ChapterFiles(context, root)
    }

    internal fun reindex(type: StoredType) = when (type) {
        StoredType.MANGA -> mangaIndex().invalidateCache()
        StoredType.NOVELS -> novelIndex().invalidate()
    }

    suspend fun finish(type: StoredType, owner: Long, recovery: Long, fresh: Boolean, giveUp: Boolean = false) {
        withContext(NonCancellable) {
            if (!giveUp || !abandoned(type, recovery)) transfer(type, owner, recovery, fresh)
            reindex(type)
        }
    }

    /**
     * Whether a move was dropped because its file is gone or was left in another storage folder. Nothing on disk
     * is touched, and the chapter still finds a surviving file through its former link.
     */
    private suspend fun abandoned(type: StoredType, recovery: Long): Boolean {
        val directory = checkNotNull(root(type))
        return transfers.abandon(recovery, directory.uri.toString(), ChapterFiles(context, directory))
    }

    internal suspend fun transfer(type: StoredType, owner: Long, recovery: Long, fresh: Boolean) {
        val directory = checkNotNull(root(type))
        val key = directory.uri.toString()
        transfers.finish(recovery, key, ChapterFiles(context, directory), fresh) { record, undo ->
            val id = ledger.checkTransfer(type, owner, recovery, record, undo)
            check(root(type)?.uri == directory.uri && ready(type, id))
        }
    }
}
