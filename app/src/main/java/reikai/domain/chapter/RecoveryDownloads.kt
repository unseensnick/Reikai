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
import reikai.domain.library.StoredType
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadManager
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
        if (matches.isEmpty() && release.claims.isEmpty()) return null
        val file = matches.single()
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
        val suffix = if (type == StoredType.MANGA && saved.path.endsWith(".cbz", true)) ".cbz" else ""
        val name = guard.primary(type, current.copy(url = next)) + suffix
        val path = saved.path.substringBeforeLast('/') + "/" + name
        check(name !in unfinished)
        if (ChapterFiles.pathKey(saved.path) == ChapterFiles.pathKey(path)) return null
        check(ownership(row.owner).destinationFree(row.id, name, displacing))
        return FileBinding(saved.root, saved.path, path, saved.proof)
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
        val listed = guard.listing(type, owner, releases.values, strict)
        val files = listed?.associateByTo(sortedMapOf(String.CASE_INSENSITIVE_ORDER)) {
            checkNotNull(it.name)
        }
        check(root?.uri == root(type)?.uri)
        return ReleaseFiles(context, root, type, guard, releases, files, transfers)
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
