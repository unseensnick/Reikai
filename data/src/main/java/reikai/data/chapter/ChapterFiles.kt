package reikai.data.chapter

import android.content.ContentResolver
import android.content.Context
import android.provider.DocumentsContract
import com.hippo.unifile.UniFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import reikai.storage.IN_FLIGHT_SUFFIX
import reikai.storage.createNew
import reikai.storage.deleteFile
import reikai.storage.listOrNull
import reikai.storage.rename
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID

/** Relative paths are scoped to the storage root already checked by the caller against its claim. */
class ChapterFiles(private val context: Context, private val root: UniFile) {

    /** Only a complete listing of the expected parent can establish absence during replay. */
    suspend fun present(path: String): Boolean = onDisk {
        find(parent(path), segments(path).last()) != null
    }

    suspend fun proof(path: String): String = onDisk { snapshot(resolve(path)).proof }

    suspend fun verified(path: String, proof: String): UniFile = onDisk { checked(path, proof).file }

    suspend fun read(path: String, proof: String, child: String? = null): ByteArray = open(path, proof).read(child)

    /** Keep the verified leaf digests so a turn reads one page rather than hashing the entire folder again. */
    suspend fun open(path: String, proof: String): ChapterRead = onDisk {
        val chapter = checked(path, proof)
        val leaves = linkedMapOf<String, Item>()
        fun collect(item: Item, relative: String) {
            if (item.children == null) {
                leaves[relative] = item
            } else {
                item.children.forEach { collect(it, if (relative.isEmpty()) it.name else "$relative/${it.name}") }
            }
        }
        collect(chapter, "")
        ChapterRead(leaves.keys.toList().takeIf { chapter.children != null }) { child, target, max ->
            val part = leaves[child ?: ""] ?: uncertain()
            onDisk {
                if (stream(part.file, target, max) != part.proof) uncertain()
            }
        }
    }

    class ChapterRead internal constructor(
        val names: List<String>?,
        private val checkedWrite: suspend (String?, OutputStream, Long) -> Unit,
    ) {
        /** Read from the captured listing only and compare the actual bytes before returning them. */
        suspend fun read(child: String? = null, limit: Long = MAX_READ): ByteArray {
            val bytes = ByteArrayOutputStream()
            checkedWrite(child, bytes, minOf(limit, MAX_READ))
            return bytes.toByteArray()
        }

        /** Stream into a private staging file. Do not expose the output until verification succeeds. */
        suspend fun writeTo(staging: OutputStream) = checkedWrite(null, staging, Long.MAX_VALUE)
    }

    suspend fun copy(from: String, to: String, proof: String): UniFile =
        transfer(from, to, proof, allowExisting = false)

    /** Only replay a recorded transfer after checking both claims. Never adopt an existing file on a fresh copy. */
    suspend fun resume(from: String, to: String, proof: String): UniFile =
        transfer(from, to, proof, allowExisting = true)

    private suspend fun transfer(from: String, to: String, proof: String, allowExisting: Boolean): UniFile = onDisk {
        val a = pathKey(from) + "/"
        val b = pathKey(to) + "/"
        if (a.startsWith(b) || b.startsWith(a)) uncertain()
        val source = checked(from, proof)
        val parent = parent(to)
        val name = segments(to).last()
        if (find(parent, name) != null) {
            if (!allowExisting) uncertain()
            return@onDisk checked(to, proof).file
        }
        // A process killed during write leaves only this claim's private staging sibling.
        val staging = stageName(to, proof)
        find(parent, staging)?.let { interrupted ->
            if (!allowExisting) uncertain()
            purgeRemainder(parent, source, interrupted, partialWrite = true)
        }
        val temp = write(source, parent, staging)
        if (snapshot(temp).proof != proof) uncertain()
        checked(from, proof)
        move(parent, temp, name)
        checked(to, proof).file
    }

    private suspend fun move(parent: UniFile, file: UniFile, name: String): UniFile {
        currentCoroutineContext().ensureActive()
        if (find(parent, name) != null) uncertain()
        validate(file)
        val raw = file.raw()
        if (raw != null) {
            // File.renameTo replaces an occupied name. Files.move refuses an existing target.
            val _ = Files.move(raw.toPath(), raw.toPath().resolveSibling(name))
        } else if (!file.rename(name)) {
            uncertain()
        }
        return find(parent, name) ?: uncertain()
    }

    /** Publish the whole absence at once. Until the database commits the chapter can be put back intact. */
    suspend fun retire(path: String, proof: String): Retirement = onDisk {
        val item = checked(path, proof)
        val folder = parent(path)
        val name = retiredName(path, proof)
        val parked = move(folder, item.file, name)
        if (snapshot(parked).proof != proof || find(folder, item.name) != null) uncertain()
        Retirement(this@ChapterFiles, path, proof)
    }

    class Retirement internal constructor(
        private val files: ChapterFiles,
        private val path: String,
        private val proof: String,
    ) {
        suspend fun restore() = files.restoreRetired(path, proof)

        suspend fun finish() = files.onDisk {
            val parent = files.parent(path)
            val file = files.find(parent, retiredName(path, proof)) ?: return@onDisk
            val item = files.snapshot(file)
            if (item.proof != proof) uncertain()
            files.purge(parent, item)
        }
    }

    /** Only a surviving manual removal claim with no pending transfer authorizes rollback. */
    suspend fun restoreRetired(path: String, proof: String): Boolean = onDisk {
        val folder = parent(path)
        val file = find(folder, retiredName(path, proof)) ?: return@onDisk false
        if (snapshot(file).proof != proof) uncertain()
        move(folder, file, segments(path).last())
        checked(path, proof)
        true
    }

    /** A successful copy alone does not grant permission to retire its source. */
    suspend fun delete(path: String, proof: String) = retire(path, proof).finish()

    /** On transfer replay only, the verified destination supplies the manifest of the retired folder. */
    suspend fun finishRetired(path: String, proof: String, verifiedDestination: String) = onDisk {
        val folder = parent(path)
        if (find(folder, segments(path).last()) != null) uncertain()
        val file = find(folder, retiredName(path, proof)) ?: return@onDisk
        purgeRemainder(folder, checked(verifiedDestination, proof), file, partialWrite = false)
    }

    private suspend fun purgeRemainder(parent: UniFile, expected: Item, scratch: UniFile, partialWrite: Boolean) {
        val remaining = snapshot(scratch, allowEmpty = true)
        suspend fun verify(original: Item, part: Item) {
            if (part.proof == original.proof) return
            if (part.children != null && original.children != null) {
                val children = original.children.associateBy { it.name }
                part.children.forEach { verify(children[it.name] ?: uncertain(), it) }
            } else if (partialWrite && part.children == null && original.children == null) {
                val count = part.file.length()
                if (count !in 0L until original.file.length() || stream(original.file, prefix = count) != part.proof) {
                    uncertain()
                }
            } else {
                uncertain()
            }
        }
        verify(expected, remaining)
        purge(parent, remaining)
    }

    private suspend fun purge(folder: UniFile, item: Item) {
        remove(item)
        if (item.children != null && item.file.raw() == null) {
            // SAF has no nonrecursive directory delete. Keep the empty skeleton hidden, freeing the claim name.
            move(folder, item.file, ".reikai-${UUID.randomUUID()}$IN_FLIGHT_SUFFIX")
        }
    }

    private suspend fun remove(item: Item) {
        val children = item.children
        if (children == null) {
            if (stream(item.file) != item.proof || !item.file.deleteFile()) uncertain()
            return
        }
        children.forEach { remove(it) }
        val raw = item.file.raw()
        if (raw != null) {
            Files.delete(raw.toPath())
        } else {
            // Leave nested directories in place. Parking each one changes its parent's verified listing.
            val directories = children.filter { it.children != null }.mapTo(hashSetOf()) { it.name }
            val left = item.file.listOrNull(context) ?: uncertain()
            if (left.size != directories.size ||
                left.any { !it.isDirectory || !directories.remove(it.name ?: uncertain()) }
            ) {
                uncertain()
            }
        }
    }

    private suspend fun write(source: Item, parent: UniFile, name: String): UniFile {
        currentCoroutineContext().ensureActive()
        val made = parent.createNew(context, name, directory = source.children != null)
        // Providers can strip or normalize extensions based on the MIME type. Restore the
        // exact name before streaming so HTML links and the verified manifest remain valid.
        val target = if (made.name == name) made else move(parent, made, name)
        validate(target)
        if (source.children != null) {
            source.children.forEach { write(it, target, it.name) }
        } else {
            val copied = target.openOutputStream().use { stream(source.file, it) }
            if (copied != source.proof) uncertain()
        }
        return target
    }

    private suspend fun checked(path: String, expected: String): Item =
        snapshot(resolve(path)).takeIf { it.proof == expected } ?: uncertain()

    private fun parent(path: String): UniFile =
        segments(path).dropLast(1).fold(root) { folder, name -> find(folder, name) ?: uncertain() }

    private fun resolve(path: String): UniFile =
        segments(path).fold(root) { folder, name -> find(folder, name) ?: uncertain() }

    private fun find(folder: UniFile, name: String): UniFile? {
        validate(folder)
        val listed = folder.listOrNull(context) ?: uncertain()
        val key = foldName(name)
        val candidates = listed.filter { foldName(it.name ?: uncertain()) == key }
        if (candidates.isEmpty()) return null
        val exact = candidates.singleOrNull()?.takeIf { it.name == name } ?: uncertain()
        validate(exact)
        return exact
    }

    private fun UniFile.raw(): File? =
        if (uri.scheme == ContentResolver.SCHEME_FILE) File(uri.path ?: uncertain()) else null

    private fun validate(file: UniFile) {
        val raw = file.raw()
        if (raw != null) {
            val base = root.raw()?.canonicalFile?.toPath() ?: uncertain()
            if (!raw.canonicalFile.toPath().startsWith(base) || Files.isSymbolicLink(raw.toPath())) uncertain()
            if (!raw.isDirectory && !Files.isRegularFile(raw.toPath(), LinkOption.NOFOLLOW_LINKS)) uncertain()
        } else {
            if (!DocumentsContract.isTreeUri(file.uri) || file.uri.authority != root.uri.authority ||
                DocumentsContract.getTreeDocumentId(file.uri) != DocumentsContract.getTreeDocumentId(root.uri)
            ) {
                uncertain()
            }
        }
    }

    private class Item(val file: UniFile, val name: String, val proof: String, val children: List<Item>?)

    // Hash every leaf, including hidden entries. Frame child names so different splits cannot share a digest.
    // Omit the outer name alone, since that is what a relink may change.
    private suspend fun snapshot(file: UniFile, depth: Int = 0, allowEmpty: Boolean = false): Item {
        currentCoroutineContext().ensureActive()
        if (depth > MAX_DEPTH) uncertain()
        validate(file)
        val name = file.name ?: uncertain()
        validateName(name)
        if (file.isFile) return Item(file, name, stream(file), null)
        if (!file.isDirectory) uncertain()
        val listed = file.listOrNull(context) ?: uncertain()
        if (depth == 0 && !allowEmpty && listed.isEmpty()) uncertain()
        val seen = mutableSetOf<String>()
        val children = listed.map {
            if (!seen.add(foldName(it.name ?: uncertain()))) uncertain()
            snapshot(it, depth + 1)
        }.sortedBy { it.name }
        val digest = MessageDigest.getInstance("SHA-256")
        for (child in children) {
            digest.update(child.name.encodeToByteArray())
            digest.update(0)
            digest.update(child.proof.encodeToByteArray())
        }
        return Item(file, name, "d1:" + digest.digest().toHexString(), children)
    }

    private suspend fun stream(
        file: UniFile,
        output: OutputStream? = null,
        limit: Long = Long.MAX_VALUE,
        prefix: Long? = null,
    ): String {
        validate(file)
        val length = file.length()
        if (length !in 0..limit || !file.isFile) uncertain()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        file.openInputStream().use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (n == 0 || total > length) uncertain()
                val hashed = if (prefix == null) n else (prefix - total + n).coerceIn(0, n.toLong()).toInt()
                digest.update(buffer, 0, hashed)
                output?.write(buffer, 0, n)
            }
        }
        if (total != length || file.length() != total) uncertain()
        return "f1:" + digest.digest().toHexString()
    }

    private suspend fun <T> onDisk(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        try {
            operations.withLock { block() }
        } catch (e: SecurityException) {
            throw IOException("Storage permission unavailable", e)
        }
    }

    companion object {
        private const val MAX_DEPTH = 32
        private const val MAX_READ = 64L * 1024 * 1024
        private val operations = Mutex()

        private val scratch = Regex(
            """\.reikai-([a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}|""" +
                """(stage|retired)-[a-f0-9]{64})$IN_FLIGHT_SUFFIX""",
        )

        fun isScratch(name: String): Boolean = scratch.matches(name)

        private fun key(path: String, proof: String): String = MessageDigest.getInstance("SHA-256")
            .digest("$path\u0000$proof".encodeToByteArray()).toHexString()

        internal fun stageName(path: String, proof: String) = ".reikai-stage-${key(path, proof)}$IN_FLIGHT_SUFFIX"

        private fun retiredName(path: String, proof: String) = ".reikai-retired-${key(path, proof)}$IN_FLIGHT_SUFFIX"

        fun pathKey(path: String): String = segments(path).joinToString("/") { foldName(it) }

        private fun segments(path: String): List<String> = path.split('/').also {
            if (it.size > MAX_DEPTH || it.any(::isScratch)) uncertain()
            it.forEach(::validateName)
        }

        private fun foldName(name: String): String =
            Normalizer.normalize(name, Normalizer.Form.NFKC).uppercase().lowercase()

        private fun validateName(name: String) {
            val folded = foldName(name)
            if (folded.isBlank() || folded.endsWith('.') || folded.endsWith(' ') ||
                folded.any { it == '/' || it == '\\' || it.isISOControl() }
            ) {
                uncertain()
            }
        }

        private fun uncertain(): Nothing = throw IOException("Chapter storage could not be verified")
    }
}
