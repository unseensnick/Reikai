package reikai.domain.chapter

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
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
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadManager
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
) {
    private val storage get() = ChapterFiles(context, checkNotNull(root))
    private var index: DownloadOwnership? = null
    private val unfinished = entries?.keys.orEmpty().mapNotNullTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) {
        DownloadIndexRules.unfinishedBase(it)
    }

    private suspend fun ownership(owner: Long): DownloadOwnership = index ?: checkNotNull(
        guard.ownership(type, owner, releases, checkNotNull(entries).values),
    ).also { index = it }

    private fun matches(release: DownloadRelease): List<UniFile> {
        val listed = checkNotNull(entries)
        val names = guard.names(type, release)
        check(
            names.none {
                it in unfinished ||
                    (it in listed && DownloadIndexRules.unfinishedBase(it) != null)
            },
        )
        return names.mapNotNull { listed[it] }.distinctBy { it.name }
    }

    /** Only a successfully enumerated parent can prove absence. A filename alone never overrides a claim. */
    suspend fun locate(row: ReleaseRow): VerifiedDownload? {
        val release = releases.getValue(row.id)
        check(release.owner == row.owner && release.url == row.url && release.unavailableAt == row.since)
        val matches = matches(release)
        if (matches.isEmpty()) {
            check(release.claims.isEmpty())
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
        val rootId = checkNotNull(root).uri.toString()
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
        check(target.since == null && !target.protected && target.owner == release.owner && target.url == release.url)
        check(release.unavailableAt == null && release.claims.isEmpty() && release.aliases.isEmpty())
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
    ): FileBinding? {
        val current = releases.getValue(row.id)
        if (displacing != null) check(releases.getValue(displacing).url == next)
        val owners = ownership(row.owner)
        val target = current.copy(url = next)
        val source = saved.path.substringAfterLast('/')
        val sourceBase = type.downloadBase(source)
        // An unchanged address may still need a move. Releasing a claim would let a live sibling
        // read the shared legacy file, even if that sibling has its own hashed copy.
        val preferred = if (current.url != next) guard.primary(type, target) else sourceBase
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

    fun ready(type: StoredType, id: Long): Boolean = when (type) {
        StoredType.MANGA -> manga().let { it.isQueueRestored && it.getQueuedDownloadOrNull(id) == null }
        StoredType.NOVELS -> novels().let {
            it.isQueueRestored &&
                it.queueState.value.none { job -> job.chapterId == id }
        }
    }

    suspend fun scan(type: StoredType, owner: Long, strict: Boolean = true): ReleaseFiles {
        val root = root(type)
        val releases = guard.owners(type, owner).associateBy { it.id }
        // A claim in a former root must block its own release, not unrelated rows in the title.
        val listed = guard.listing(type, owner, emptyList(), strict)
        val files = listed?.associateByTo(sortedMapOf(String.CASE_INSENSITIVE_ORDER)) {
            checkNotNull(it.name)
        }
        check(root?.uri == root(type)?.uri)
        return ReleaseFiles(context, root, type, guard, releases, files, transfers)
    }

    /** Called by explicit review only. A new root is never evidence that the old copy was deleted. */
    internal suspend fun reconcileClaim(type: StoredType, row: ReleaseRow, claim: Chapter_file_claim): Boolean {
        val id = row.recovery ?: return false
        if (row.since == null || row.pending != 0L || claim.verified != 1L || claim.recovery_id != id) return false
        val directory = root(type) ?: return false
        val rootId = directory.uri.toString()
        val disk = ChapterFiles(context, directory)
        val path = claim.relative_path
        val listing = guard.listing(type, row.owner, emptyList(), strict = true) ?: return false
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
            if (listing.any { checkNotNull(it.name) in names }) return false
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

    suspend fun finish(type: StoredType, owner: Long, recovery: Long, fresh: Boolean) {
        transfer(type, owner, recovery, fresh)
        reindex(type)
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
