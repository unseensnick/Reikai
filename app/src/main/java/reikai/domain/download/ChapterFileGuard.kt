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
import reikai.storage.rename
import reikai.storage.settledName
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager

// What a name ending in a link's hash looks like. A title can end so too, hence the comparison in [vacated].
private val HASHED = Regex("_[0-9a-f]{6}(\\.cbz|\\.html)?$", RegexOption.IGNORE_CASE)

internal fun StoredType.downloadBase(path: String): String {
    val name = path.substringAfterLast('/')
    return if (this == StoredType.MANGA && name.endsWith(".cbz", true)) name.dropLast(4) else name
}

internal fun StoredType.downloadForms(base: String) = when (this) {
    StoredType.MANGA -> setOf(base, "$base.cbz")
    StoredType.NOVELS -> setOf(base)
}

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
    return found.mapNotNullTo(hashSetOf()) { row -> row.id.takeIf(access::readable) }
}

/** Readers can reload a renamed release. A changed address needs proof from the local move journal. */
internal suspend fun <T> ChapterFileGuard.readerAccess(
    type: StoredType,
    owner: DownloadOwner,
    cached: T,
    release: (T) -> DownloadRelease,
    reload: suspend (Long) -> T?,
): Pair<T, DownloadProtection>? {
    val previous = release(cached)
    val owner = owner.copy(title = currentTitle(type, owner))
    val access = inspect(type, owner, listOf(previous))
    if (previous.id !in access.stale) return cached to access
    val current = reload(previous.id) ?: return null
    val fresh = release(current)
    if (fresh.id != previous.id || fresh.owner != previous.owner) return null
    if (fresh.url != previous.url && !verifiedMove(type, owner, fresh.id, previous.url, fresh.url)) return null
    val checked = inspect(type, owner, listOf(fresh))
    return if (fresh.id in checked.stale) null else current to checked
}

/** A stale release cannot use the source. A live release sharing a file can still use its own URL. */
data class DownloadProtection(
    val stale: Set<Long>,
    val occupied: Set<Long>,
    val needsListing: Set<Long> = emptySet(),
    val destinations: Map<Long, String> = emptyMap(),
    val copies: Map<Long, UniFile> = emptyMap(),
) {
    fun blocked(id: Long) = id in stale || id in occupied

    fun writable(id: Long) = id !in stale && (id !in occupied || id in destinations)

    fun readable(id: Long) = !blocked(id) && (id !in needsListing || id in copies)

    // Sync may have written the new label already. The caller checks the row on the live side of that change.
    internal fun renameShared(
        context: Context,
        id: Long,
        previous: DownloadProtection,
        oldFile: UniFile?,
        newName: String,
    ): Boolean {
        if (id in previous.occupied || (id in occupied && id !in destinations) || id in copies) return false
        val file = (if (id in previous.needsListing) previous.copies[id] else oldFile) ?: return false
        val base = destinations[id] ?: newName
        val archive = file.isFile && file.name.orEmpty().endsWith(".cbz", true)
        val target = if (archive) "$base.cbz" else base
        val listed = file.parentFile?.listOrNull(context) ?: return false
        if (listed.any {
                val name = it.name ?: return false
                val final = DownloadIndexRules.unfinishedBase(name) ?: name
                final.equals(base, true) || final.equals("$base.cbz", true)
            }
        ) {
            return false
        }
        return file.rename(target)
    }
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

    internal fun vacant(fileName: String) = fileName !in entries && fileName !in claims

    fun destinationFree(id: Long, fileName: String, displacing: Long? = null): Boolean {
        val owner = targets[id] ?: return false
        if (owner.displaced || !vacant(fileName)) return false
        if (displacing != null) {
            val target = targets[displacing] ?: return false
            if (target.id == id || target.owner != owner.owner || target.unavailableAt != null ||
                target.claims.isNotEmpty()
            ) {
                return false
            }
        }
        return !reservedByOther(id, fileName, displacing)
    }

    internal fun reservedByOther(id: Long, fileName: String, displacing: Long?): Boolean {
        val first = candidates[fileName] ?: return false
        if (first != id && first != displacing) return true
        return shared[fileName].orEmpty().any { it != id && it != displacing }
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
    internal fun titleFolder(title: String) = manga.getMangaDirName(title)

    internal suspend fun removeCopiedPartial(folder: UniFile, partial: UniFile, chapterId: Long) {
        // Avoid a listing or a hash of every successful download when there is no prior attempt.
        if (folder.findFile(ChapterFiles.partialName(chapterId)) == null) return
        val root = storage.getDownloadsDirectory() ?: return
        if (folder.parentFile?.parentFile?.uri != root.uri) return
        val path = listOfNotNull(folder.parentFile?.name, folder.name, partial.name)
        if (path.size != 3) return
        val parked = path.take(2).plus(ChapterFiles.partialName(chapterId)).joinToString("/")
        if (store.claimPaths(StoredType.MANGA).any { it.second.equals(parked, true) }) return
        ChapterFiles(context, root).removeCopiedPartial(path.joinToString("/"), chapterId)
    }

    internal suspend fun owner(type: StoredType, id: Long) = store.owner(type, id)

    /** The title [owner]'s folder has now, for a caller that read the series before a refresh renamed it. */
    internal suspend fun currentTitle(type: StoredType, owner: DownloadOwner): String =
        store.owner(type, owner.id)?.takeIf { it.source == owner.source }?.title ?: owner.title

    internal suspend fun verifiedMove(type: StoredType, owner: DownloadOwner, id: Long, from: String, to: String) =
        store.verifiedMove(type, owner, id, from, to)

    suspend fun owners(type: StoredType, owner: Long): List<DownloadRelease> = store.all(type, listOf(owner))

    fun primary(type: StoredType, release: DownloadRelease): String = with(release) {
        when (type) {
            StoredType.MANGA -> manga.getChapterDirName(name, scanlator, url)
            StoredType.NOVELS -> novels.chapterFileName(name, url)
        }
    }

    internal fun hashed(type: StoredType, release: DownloadRelease): String = with(release) {
        when (type) {
            StoredType.MANGA -> manga.getChapterDirName(name, scanlator, url, enableChapterNameHash = true)
            StoredType.NOVELS -> novels.chapterFileName(name, url, true)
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
        val separated = vacated(type, title.id)
        if (siblings.isEmpty() && separated.isEmpty()) return DownloadProtection(stale, emptySet())
        val retained = store.reserved(type, siblings)
        val reserved = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        separated.flatMapTo(reserved) { type.downloadForms(type.downloadBase(it)) }
        val nonRedirectable = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        val protected = hashSetOf<Long>()
        for (row in retained) {
            if (row.unavailableAt == null && row.claims.isEmpty()) continue
            protected += row.id
            for (name in names(type, row)) {
                reserved += name
                reserved += name + IN_FLIGHT_SUFFIX
                if (row.owner != title.id) {
                    nonRedirectable += name
                    nonRedirectable += name + IN_FLIGHT_SUFFIX
                }
            }
            for (claim in row.claims) {
                val name = claim.path.substringAfterLast('/')
                if (!claim.verified) nonRedirectable += name
            }
        }
        val occupied = hashSetOf<Long>()
        val ambiguous = mutableMapOf<Long, Pair<String, Set<String>>>()
        for (row in chapters) {
            if (row.id in protected) {
                occupied += row.id
                continue
            }
            val candidates = names(type, row)
            val shared = candidates.filter { it in reserved || it + IN_FLIGHT_SUFFIX in reserved }
            if (shared.isEmpty()) continue
            val hash = hashed(type, row)
            // A retained alias or a pending transfer cannot be bypassed with the same hash.
            if (hash in reserved || hash + IN_FLIGHT_SUFFIX in reserved ||
                (type == StoredType.MANGA && "$hash.cbz" in reserved) ||
                shared.any { it in nonRedirectable || it + IN_FLIGHT_SUFFIX in nonRedirectable }
            ) {
                occupied += row.id
                continue
            }
            ambiguous[row.id] = hash to candidates
        }
        if (ambiguous.isEmpty()) return DownloadProtection(stale, occupied)
        val disk = files(type, title, emptyList(), strict = false)
            ?: return DownloadProtection(stale, occupied + ambiguous.keys, ambiguous.keys)
        val present = disk.associateByTo(sortedMapOf(String.CASE_INSENSITIVE_ORDER)) { checkNotNull(it.name) }
        val unfinished = present.keys.mapNotNullTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) {
            DownloadIndexRules.unfinishedBase(it)
        }
        val destinations = mutableMapOf<Long, String>()
        val copies = mutableMapOf<Long, UniFile>()
        for ((id, choice) in ambiguous) {
            val (hash, candidates) = choice
            val (shared, unique) = candidates.partition { it in reserved || it + IN_FLIGHT_SUFFIX in reserved }
            val matches = unique.mapNotNull { present[it] }.distinctBy { it.name }
            if (shared.any { it in unfinished } || matches.size > 1) {
                occupied += id
                continue
            }
            // Even on an empty disk a new unhashed file would become ambiguous on the next open.
            destinations[id] = hash
            val copy = matches.singleOrNull()
            if (copy != null) {
                copies[id] = copy
            } else if (shared.any { it in present }) {
                occupied += id
            }
        }
        return DownloadProtection(stale, occupied, ambiguous.keys, destinations, copies)
    }

    internal fun novelVersion() = store.novelVersion()

    // Badge reads are synchronous. Refresh their exclusions in batches, independently of a disk rescan.
    internal fun reservations(type: StoredType) = store.watchOwners(type)
        .debounce(150L)
        .map {
            val owners = store.owners(type, protectedOnly = true).associateBy { it.id }
            val reserved = store.reserved(type, owners.keys)
            val separated = vacated(type)
            val sourcesById = if (type == StoredType.MANGA && (reserved.isNotEmpty() || separated.isNotEmpty())) {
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
            Triple(sourcesById, directories, reserved) to separated
        }
        // Page saves also invalidate the chapter table. Only regenerate names and hashes for changed inputs.
        .distinctUntilChanged()
        .map { (snapshot, separated) ->
            val (sourcesById, directories, reserved) = snapshot
            val folders = mutableMapOf<String, MutableSet<String>>()
            fun add(source: String, title: String, names: Set<String>) {
                folders.getOrPut("$source/$title".lowercase()) {
                    sortedSetOf(String.CASE_INSENSITIVE_ORDER)
                }.addAll(names)
            }
            fun addPath(relative: String, names: Set<String>) {
                val path = relative.split('/')
                if (path.size != 3) return
                val source = if (type == StoredType.NOVELS) path[0].substringBefore(" [") else path[0]
                add(source, path[1], names)
            }
            for (row in reserved) {
                val (folder, title) = directories.getValue(row.owner)
                val names = names(type, row)
                add(folder, title, names)
                for (claim in row.claims) addPath(claim.path, names)
            }
            for (path in separated) addPath(path, type.downloadForms(type.downloadBase(path)))
            DownloadReservations(sourcesById, folders)
        }
        .distinctUntilChanged()

    /**
     * The paths recovery moved a file off, of [owner] or of every series, which stay free for an undo. One carrying
     * the hash of a listed chapter's own link is left out: it is the only name that chapter can download under.
     */
    private suspend fun vacated(type: StoredType, owner: Long? = null): List<String> {
        val paths = store.separatedPaths(type).filterKeys { owner == null || it == owner }
        val hashed = paths.filterValues { it.any(HASHED::containsMatchIn) }.keys
        if (hashed.isEmpty()) return paths.values.flatten()
        val own = store.all(type, hashed).filter { it.unavailableAt == null }
            .mapTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) { hashed(type, it) }
        return paths.values.flatten().filterNot { type.downloadBase(it) in own }
    }

    suspend fun protectedFolder(type: StoredType, title: DownloadOwner): Boolean =
        sharing(type, title, protectedOnly = true).isNotEmpty()

    /**
     * What of [files], the whole of [title]'s own folder, no kept chapter may have: what deleting the series takes
     * beside the chapters it still lists. Anything set aside is kept, and so is the whole folder while a series
     * renamed since still has a file in it, whose other chapters no claim names.
     */
    internal suspend fun unclaimed(type: StoredType, title: DownloadOwner, files: List<UniFile>): List<UniFile> {
        val owners = sharing(type, title, protectedOnly = true)
        if (owners.any { it != title.id }) return emptyList()
        val kept = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        store.reserved(type, owners).forEach { kept += names(type, it) }
        vacated(type, title.id).flatMapTo(kept) { type.downloadForms(type.downloadBase(it)) }
        return files.filter { file ->
            val name = file.name ?: return@filter false
            !name.startsWith('.') && name !in kept &&
                DownloadIndexRules.unfinishedBase(name)?.let { it in kept } != true
        }
    }

    // A missing chapter reserves names for download and deletion, but only a file or an unresolved
    // claim ties a title to its old folder. A move can also bring a file into a sibling's reserved name.
    internal suspend fun blocksTitleMove(type: StoredType, owner: DownloadOwner, newTitle: String): Boolean {
        val folders = listOf(owner, owner.copy(title = newTitle))
        val ids = folders.flatMap { sharing(type, it, protectedOnly = true) }.distinct()
        if (ids.isEmpty()) return false
        val rows = store.reserved(type, ids)
        if (rows.any { it.claims.isNotEmpty() }) return true
        val reserved = rows.flatMapTo(sortedSetOf(String.CASE_INSENSITIVE_ORDER)) { names(type, it) }
        return folders.any { folder ->
            runCatchingCancellable {
                files(type, folder, emptyList(), strict = true)?.any { checkNotNull(it.name) in reserved } != false
            }.getOrDefault(true)
        }
    }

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
        names: (DownloadRelease) -> Set<String> = { names(type, it) },
    ): DownloadOwnership? = withIOContext {
        val title = store.owner(type, owner) ?: return@withIOContext null
        val root = root(type) ?: return@withIOContext null
        if (releases.values.any { it.owner != owner }) return@withIOContext null
        val siblings = sharing(type, title, protectedOnly = false) - owner
        val group = if (siblings.isEmpty()) releases.values else releases.values + store.all(type, siblings)
        DownloadOwnership(root.uri.toString(), releases, files, group, names)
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
            val key = it.name?.let(::settledName) ?: return@withIOContext null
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
            settledName(name).equals(folder, true)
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
