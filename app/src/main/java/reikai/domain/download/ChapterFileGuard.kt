package reikai.domain.download

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.download.DownloadProvider
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import reikai.data.chapter.ChapterFiles
import reikai.data.chapter.DownloadClaim
import reikai.data.chapter.DownloadOwner
import reikai.data.chapter.DownloadRelease
import reikai.data.chapter.DownloadReleases
import reikai.domain.library.StoredType
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.download.NovelDownloadProvider
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.listOrNull
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager

internal fun Manga.downloadOwner() = DownloadOwner(id, source.toString(), title)

internal fun Novel.downloadOwner() = DownloadOwner(id, source, title)

internal fun Chapter.downloadRelease() = DownloadRelease(mangaId, id, url, name, scanlator, null)

internal fun NovelChapter.downloadRelease() = DownloadRelease(novelId, id, url, name, scanlator, null)

internal suspend fun ChapterFileGuard.readableDownloads(
    type: StoredType,
    title: DownloadOwner,
    found: List<DownloadRelease>,
): Set<Long> {
    if (found.isEmpty()) return emptySet()
    val access = inspect(type, title, found)
    return found.mapNotNullTo(hashSetOf()) { row -> row.id.takeUnless(access::blocked) }
}

/** A stale release cannot use the source. A live release sharing a file can still use its own URL. */
data class DownloadProtection(
    val stale: Set<Long>,
    val occupied: Set<Long>,
    val needsListing: Set<Long> = emptySet(),
) {
    fun blocked(id: Long) = id in stale || id in occupied
}

/**
 * Bound to one trusted listing under the chapter-file lock. A source can replace the address of
 * every release at once, so build the reverse name index once for that scan.
 */
class DownloadOwnership internal constructor(
    private val root: String,
    private val targets: Map<Long, DownloadRelease>,
    files: Collection<UniFile>,
    releases: Collection<DownloadRelease>,
    names: (DownloadRelease) -> Set<String>,
) {
    private val entries = files.associateByTo(sortedMapOf(String.CASE_INSENSITIVE_ORDER)) { checkNotNull(it.name) }
    private val candidates = sortedMapOf<String, Long>(String.CASE_INSENSITIVE_ORDER)
    private val shared = sortedMapOf<String, MutableSet<Long>>(String.CASE_INSENSITIVE_ORDER)
    private val claims = sortedMapOf<String, DownloadClaim?>(String.CASE_INSENSITIVE_ORDER)

    init {
        for (release in releases) {
            if (release.displaced && release.claims.isEmpty()) continue
            for (name in names(release)) {
                // Keep all contenders only for collisions. A manual link can account for exactly one target.
                val first = candidates.putIfAbsent(name, release.id)
                if (first != null && first != release.id) {
                    shared.getOrPut(name) { mutableSetOf(first) }.add(release.id)
                }
            }
            for (claim in release.claims) {
                val name = claim.path.substringAfterLast('/')
                claims[name] = if (name in claims) null else claim
            }
        }
    }

    /** A name is only a candidate. The caller still verifies the contents against the recorded proof. */
    fun exclusive(id: Long, fileName: String): Boolean {
        val target = targets[id] ?: return false
        val file = entries[fileName]?.takeIf { it.name == fileName } ?: return false
        if (fileName !in claims) {
            return target.claims.isEmpty() && candidates[fileName] == id && fileName !in shared
        }
        val claim = claims[fileName] ?: return false
        val parent = file.parentFile ?: return false
        val path = "${parent.parentFile?.name}/${parent.name}/$fileName"
        return claim.chapterId == id && claim.verified && claim.root == root && claim.path == path
    }

    fun destinationFree(id: Long, fileName: String, displacing: Long? = null): Boolean {
        val owner = targets[id] ?: return false
        if (owner.displaced || fileName in entries || fileName in claims) return false
        if (displacing != null) {
            val target = targets[displacing] ?: return false
            if (target.id == id || target.owner != owner.owner || target.unavailableAt != null ||
                target.claims.isNotEmpty()
            ) {
                return false
            }
        }
        val first = candidates[fileName] ?: return true
        if (first != id && first != displacing) return false
        return shared[fileName].orEmpty().all { it == id || it == displacing }
    }
}

@Inject
class ChapterFileGuard(
    private val context: Context,
    private val store: DownloadReleases,
    private val manga: DownloadProvider,
    private val novels: NovelDownloadProvider,
    private val sources: SourceManager,
    private val storage: StorageManager,
) {
    suspend fun owners(type: StoredType, owner: Long): List<DownloadRelease> = store.all(type, listOf(owner))

    fun primary(type: StoredType, release: DownloadRelease): String = with(release) {
        when (type) {
            StoredType.MANGA -> manga.getChapterDirName(name, scanlator, url)
            StoredType.NOVELS -> novels.chapterFileName(name, url)
        }
    }

    fun names(type: StoredType, release: DownloadRelease): Set<String> = buildSet {
        for (address in listOf(release.url) + release.aliases) {
            addAll(
                when (type) {
                    StoredType.MANGA -> manga.getValidChapterDirNames(release.name, release.scanlator, address)
                    StoredType.NOVELS -> novels.validChapterFileNames(release.name, address)
                },
            )
        }
        release.claims.forEach { add(it.path.substringAfterLast('/')) }
    }

    /** A queue can outlive its row. Compare the actual title and address at the point of use. */
    suspend fun inspect(
        type: StoredType,
        title: DownloadOwner,
        chapters: List<DownloadRelease>,
    ): DownloadProtection {
        val current = store.owner(type, title.id)
        val ids = chapters.mapTo(mutableSetOf()) { it.id }
        if (current != title) return DownloadProtection(ids, emptySet())
        val rows = store.targets(type, title.id, ids).associateBy { it.id }
        val stale = chapters.filterNot { it == rows[it.id] }.mapTo(hashSetOf()) { it.id }
        val siblings = sharing(type, title, protectedOnly = true)
        if (siblings.isEmpty()) return DownloadProtection(stale, emptySet())
        val retained = store.reserved(type, siblings)
        val reserved = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        val claimed = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        val protected = hashSetOf<Long>()
        for (row in retained) {
            if (row.unavailableAt == null && row.claims.isEmpty()) continue
            protected += row.id
            for (name in names(type, row)) {
                reserved += name
                reserved += name + IN_FLIGHT_SUFFIX
            }
            for (claim in row.claims) {
                val name = claim.path.substringAfterLast('/')
                claimed += name
                claimed += name + IN_FLIGHT_SUFFIX
            }
        }
        val occupied = hashSetOf<Long>()
        val ambiguous = mutableMapOf<Long, List<String>>()
        for (row in chapters) {
            val primary = primary(type, row)
            if (row.id in protected || primary in reserved || primary + IN_FLIGHT_SUFFIX in reserved ||
                (type == StoredType.MANGA && "$primary.cbz" in reserved)
            ) {
                occupied += row.id
                continue
            }
            val shared = names(type, row).filter { it in reserved || it + IN_FLIGHT_SUFFIX in reserved }
            if (shared.any { it in claimed || it + IN_FLIGHT_SUFFIX in claimed }) {
                occupied += row.id
            } else if (shared.isNotEmpty()) {
                ambiguous[row.id] = shared
            }
        }
        // Different hash suffixes can still share an old, unhashed spelling. Only a trusted
        // listing can tell us that no file, partial write or set-aside copy uses that spelling.
        if (ambiguous.isNotEmpty()) {
            val claims = retained.filter { it.owner == title.id }.flatMap { it.claims }
            val disk = files(type, title, claims, strict = false)
            if (disk == null) {
                occupied += ambiguous.keys
            } else {
                val present = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
                for (file in disk) {
                    val name = checkNotNull(file.name)
                    present += name
                    DownloadIndexRules.unfinishedBase(name)?.let { present += it }
                }
                for ((id, shared) in ambiguous) {
                    if (shared.any { it in present || it + IN_FLIGHT_SUFFIX in present }) occupied += id
                }
            }
        }
        return DownloadProtection(stale, occupied, ambiguous.keys)
    }

    internal fun novelVersion() = store.novelVersion()

    // Badge reads are synchronous. Refresh their exclusions in batches, independently of a disk rescan.
    internal fun reservations(type: StoredType) = store.watchOwners(type)
        .debounce(150L)
        .map {
            val owners = store.owners(type, protectedOnly = true).associateBy { it.id }
            val reserved = store.reserved(type, owners.keys)
            val sourcesById = if (type == StoredType.MANGA && reserved.isNotEmpty()) {
                (sources.getAll() + sources.getStubSources()).associate {
                    it.id.toString() to manga.getSourceDirName(it)
                }
            } else {
                emptyMap()
            }
            val directories = owners.mapValues { (_, owner) ->
                val source = sourcesById[owner.source] ?: sourceFolder(type, owner.source)
                source to manga.getMangaDirName(owner.title)
            }
            Triple(sourcesById, directories, reserved)
        }
        // Page saves also invalidate the chapter table. Only regenerate names and hashes for changed inputs.
        .distinctUntilChanged()
        .map { (sourcesById, directories, reserved) ->
            val folders = mutableMapOf<String, MutableSet<String>>()
            fun add(source: String, title: String, names: Set<String>) {
                folders.getOrPut("$source/$title".lowercase()) {
                    sortedSetOf(String.CASE_INSENSITIVE_ORDER)
                }.addAll(names)
            }
            for (row in reserved) {
                val (folder, title) = directories.getValue(row.owner)
                val names = names(type, row)
                add(folder, title, names)
                for (claim in row.claims) {
                    val path = claim.path.split('/')
                    if (path.size != 3) continue
                    val source = if (type == StoredType.NOVELS) path[0].substringBefore(" [") else path[0]
                    add(source, path[1], names)
                }
            }
            DownloadReservations(sourcesById, folders)
        }
        .distinctUntilChanged()

    suspend fun protectedFolder(type: StoredType, title: DownloadOwner): Boolean =
        sharing(type, title, protectedOnly = true).isNotEmpty()

    suspend fun protectedMangaSource(sourceId: Long, folder: String): Boolean =
        store.claimPaths(StoredType.MANGA).any { it.second.substringBefore('/').equals(folder, true) } ||
            store.owners(StoredType.MANGA, protectedOnly = true).any {
                it.source == sourceId.toString() || sourceFolder(StoredType.MANGA, it.source).equals(folder, true)
            }

    private suspend fun sharing(type: StoredType, title: DownloadOwner, protectedOnly: Boolean): List<Long> {
        val others = store.owners(type, protectedOnly)
        if (others.isEmpty()) return emptyList()
        val folders = mutableMapOf<String, String>()
        val folder = manga.getMangaDirName(title.title)
        suspend fun directory(id: String) = folders.getOrPut(id) { sourceFolder(type, id) }
        val matching = others.filter { other ->
            other.id == title.id || (
                manga.getMangaDirName(other.title).equals(folder, true) &&
                    (other.source == title.source || directory(other.source).equals(directory(title.source), true))
                )
        }.mapTo(mutableSetOf()) { it.id }
        // A title or source can have changed its display name since verification. A claim still
        // reserves the actual folder on disk if that name is reused for an unrelated title.
        for ((id, path) in store.claimPaths(type)) {
            if (id in matching) continue
            val parts = path.split('/')
            if (parts.size != 3 || !parts[1].equals(folder, true)) continue
            val key = if (type == StoredType.NOVELS) parts.first().substringBefore(" [") else parts.first()
            if (key.equals(directory(title.source), true)) matching += id
        }
        return matching.toList()
    }

    suspend fun ownership(
        type: StoredType,
        owner: Long,
        releases: Map<Long, DownloadRelease>,
        files: Collection<UniFile>,
    ): DownloadOwnership? = withIOContext {
        val title = store.owner(type, owner) ?: return@withIOContext null
        val root = root(type) ?: return@withIOContext null
        if (releases.values.any { it.owner != owner }) return@withIOContext null
        val siblings = sharing(type, title, protectedOnly = false) - owner
        val group = if (siblings.isEmpty()) releases.values else releases.values + store.all(type, siblings)
        DownloadOwnership(root.uri.toString(), releases, files, group) { names(type, it) }
    }

    private suspend fun ownership(type: StoredType, owner: Long): DownloadOwnership? {
        val files = listing(type, owner) ?: return null
        return ownership(type, owner, owners(type, owner).associateBy { it.id }, files)
    }

    suspend fun exclusive(type: StoredType, owner: Long, id: Long, fileName: String): Boolean =
        ownership(type, owner)?.exclusive(id, fileName) == true

    suspend fun destinationFree(type: StoredType, owner: Long, id: Long, fileName: String): Boolean =
        ownership(type, owner)?.destinationFree(id, fileName) == true

    /** Null means that absence is unproven. A failed or ambiguous listing never authorizes cleanup. */
    suspend fun listing(type: StoredType, owner: Long): List<UniFile>? =
        listing(type, owner, owners(type, owner), strict = true)

    internal suspend fun listing(
        type: StoredType,
        owner: Long,
        releases: Collection<DownloadRelease>,
        strict: Boolean,
    ): List<UniFile>? {
        val entry = store.owner(type, owner) ?: return null
        return files(type, entry, releases.flatMap { it.claims }, strict)
    }

    private suspend fun files(
        type: StoredType,
        entry: DownloadOwner,
        claims: List<DownloadClaim>,
        strict: Boolean,
    ): List<UniFile>? = withIOContext {
        val root = root(type) ?: return@withIOContext null
        val sourceName = sourceFolder(type, entry.source)
        if (sourceName.endsWith(IN_FLIGHT_SUFFIX)) return@withIOContext null
        if (claims.any { it.root != root.uri.toString() }) return@withIOContext null
        val folders = root.listOrNull(context) ?: return@withIOContext null
        val candidates = folders.filter {
            val key = it.name?.removeSuffix(IN_FLIGHT_SUFFIX) ?: return@withIOContext null
            val name = if (type == StoredType.NOVELS) key.substringBefore(" [") else key
            name.equals(sourceName, true)
        }
        if (candidates.isEmpty() && claims.isEmpty()) return@withIOContext emptyList()
        val source = candidates.singleOrNull() ?: return@withIOContext null
        if (!source.isDirectory || source.name!!.endsWith(IN_FLIGHT_SUFFIX)) return@withIOContext null
        val folder = manga.getMangaDirName(entry.title)
        if (folder.endsWith(IN_FLIGHT_SUFFIX)) return@withIOContext null
        val titles = source.listOrNull(context)?.filter {
            val name = it.name ?: return@withIOContext null
            name.removeSuffix(IN_FLIGHT_SUFFIX).equals(folder, true)
        } ?: return@withIOContext null
        if (titles.isEmpty() && claims.isEmpty()) return@withIOContext emptyList()
        val title = titles.singleOrNull() ?: return@withIOContext null
        if (!title.isDirectory || !title.name.equals(folder, true)) return@withIOContext null
        if (claims.any { !it.path.startsWith("${source.name}/${title.name}/") }) return@withIOContext null
        val files = title.listOrNull(context)?.filterNot { file ->
            ChapterFiles.isScratch(file.name ?: return@withIOContext null)
        } ?: return@withIOContext null
        val distinct = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        for (file in files) {
            val name = file.name ?: return@withIOContext null
            val partial = DownloadIndexRules.unfinishedBase(name) != null
            if (!distinct.add(name) || (strict && partial)) {
                return@withIOContext null
            }
        }
        files
    }

    private suspend fun sourceFolder(type: StoredType, source: String): String = when (type) {
        StoredType.MANGA -> manga.getSourceDirName(sources.getOrStub(source.toLong()))
        StoredType.NOVELS -> novels.sourceFolderKey(source)
    }

    private fun root(type: StoredType): UniFile? = when (type) {
        StoredType.MANGA -> storage.getDownloadsDirectory()
        StoredType.NOVELS -> storage.getNovelDownloadsDirectory()
    }
}
