package reikai.novel.font

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import logcat.LogPriority
import okhttp3.Request
import reikai.domain.novel.NovelPreferences
import reikai.storage.deleteFile
import reikai.storage.recoverReplaced
import reikai.storage.replace
import reikai.storage.setAsideFrom
import reikai.storage.validFileName
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.ConcurrentHashMap

/**
 * The reader fonts the user added: what is installed, and importing, downloading and removing them.
 *
 * Files live in a `fonts` folder under the storage location the user picked, so they survive a
 * reinstall and can be managed with a file manager. Everything the renderers need a real path for is
 * mirrored into the app's own files directory, because a picked folder is usually a SAF tree with no
 * file path, and both `Typeface.createFromFile` and the WebView need one.
 */
@Inject
@SingleIn(AppScope::class)
class NovelFontManager(
    private val context: Context,
    private val storageManager: StorageManager,
    private val networkHelper: NetworkHelper,
    private val novelPreferences: NovelPreferences,
) {

    private val mirrorDir: File by lazy { File(context.filesDir, "fonts").apply { mkdirs() } }

    // A font is stored and the folder recovered under it, so a recovery never meets a font halfway through its swap
    private val folderLock = Any()

    /**
     * Faces already resolved. Concurrent because a chapter renders from the main thread while an
     * import or a delete runs on IO, and a miss is cached too: `getOrPut` re-runs its body for a null
     * value, which turned a font whose file had gone into a storage lookup per chunk view.
     */
    private val typefaces = ConcurrentHashMap<String, CachedFace>()

    @Volatile
    private var catalogue: List<GoogleFont>? = null

    private val lenientJson = Json { ignoreUnknownKeys = true }

    suspend fun installed(): List<NovelFont> = withIOContext {
        // A font a store killed between its renames left set aside goes back, or the sweep below would take its copy
        val files = synchronized(folderLock) {
            storageManager.getFontsDirectory()?.listFiles()?.toList()?.let {
                recoverReplaced(it, ::isSupportedFontFile)
            }
        }
        val fonts = files.orEmpty()
            .mapNotNull { file ->
                val name = file.name ?: return@mapNotNull null
                if (!file.isFile || !isSupportedFontFile(name)) return@mapNotNull null
                NovelFont(name, fontDisplayName(name))
            }
            .sortedBy { it.displayName.lowercase() }
        // A font removed with a file manager leaves its copy behind, and nothing else would ever go
        // looking for it. Swept here because this is the one place that knows the full list, and only
        // when the folder answered with fonts: a picked folder whose provider failed its query lists as
        // empty, not unreachable, and the copies are then what mirror() falls back to. A working file is
        // another thread's copy in progress, which its move into place would then fail on.
        if (!files.isNullOrEmpty()) {
            val kept = fonts.mapTo(HashSet()) { it.fileName }
            mirrorDir.listFiles()?.forEach {
                if (it.name !in kept && !it.name.endsWith(PARTIAL_SUFFIX)) it.delete()
            }
        }
        fonts
    }

    /**
     * Copies the picked file in, refusing anything that is not a readable TTF or OTF. The name is
     * checked first because it is what the reader stores, and the header after the copy because a
     * picker reports whatever the source called the file.
     */
    suspend fun import(uri: Uri): Result<NovelFont> = withIOContext {
        val source = UniFile.fromUri(context, uri)
        val name = source?.name
        if (source == null || name == null) return@withIOContext Result.failure(FontError.Unreadable)
        if (!isSupportedFontFile(name)) return@withIOContext Result.failure(FontError.UnsupportedFormat)

        val bytes = runCatching { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }
            .getOrNull()
            ?: return@withIOContext Result.failure(FontError.Unreadable)
        if (!isSfntHeader(bytes)) return@withIOContext Result.failure(FontError.UnsupportedFormat)
        write(name, bytes)
    }

    /**
     * Fetches [family] from Google Fonts. The User-Agent is our own rather than the client default,
     * because Google picks the format from it and answers a modern browser entirely in woff2, which
     * Android cannot load. Measured: our default agent returns ten woff2 files and no TTF.
     */
    suspend fun download(family: String): Result<NovelFont> = withIOContext {
        val css = runCatchingCancellable {
            val request = Request.Builder()
                .url(CSS_URL.format(family.replace(' ', '+')))
                .header("User-Agent", "Reikai/${BuildConfig.VERSION_NAME}")
                .build()
            networkHelper.client.newCall(request).awaitSuccess().use { it.body.string() }
        }.getOrElse { return@withIOContext Result.failure(FontError.Offline) }

        val url = firstSupportedFontUrl(css) ?: return@withIOContext Result.failure(FontError.UnsupportedFormat)
        val bytes = runCatchingCancellable {
            networkHelper.client.newCall(Request.Builder().url(url).build())
                .awaitSuccess()
                .use { it.body.bytes() }
        }.getOrElse { return@withIOContext Result.failure(FontError.Offline) }

        if (!isSfntHeader(bytes)) return@withIOContext Result.failure(FontError.UnsupportedFormat)
        val extension = url.substringBefore('?').substringAfterLast('.')
        write("${family.replace(' ', '_')}.$extension", bytes)
    }

    /**
     * Every family Google Fonts offers, so the picker can be searched rather than sending the reader
     * to a browser for a name to type back. Fetched from the keyless metadata endpoint and held for
     * the session, because it is a couple of megabytes and the answer does not change while reading.
     */
    suspend fun googleFontCatalogue(): List<GoogleFont> = withIOContext {
        catalogue?.let { return@withIOContext it }
        val request = Request.Builder().url(CATALOGUE_URL).build()
        val parsed = runCatchingCancellable {
            networkHelper.client.newCall(request).awaitSuccess().use { response ->
                lenientJson.decodeFromString<GoogleFontCatalogue>(response.body.string())
            }
        }.getOrElse {
            logcat(LogPriority.WARN, it) { "Could not read the Google Fonts catalogue" }
            return@withIOContext emptyList()
        }
        parsed.familyMetadataList.also { catalogue = it }
    }

    /**
     * The fonts the user added, file name and bytes, for a backup, each read only as it is collected, so a backup
     * holds one font at a time. A file over [BACKUP_FONT_CAP] is left out, so a stray huge file in the fonts folder
     * cannot swell every backup.
     */
    fun backedUp(): Flow<Pair<String, ByteArray>> = flow {
        val dir = storageManager.getFontsDirectory() ?: return@flow
        installed().forEach { font ->
            val file = dir.findFile(font.fileName)?.takeIf { it.length() in 1..BACKUP_FONT_CAP } ?: return@forEach
            runCatching { file.openInputStream().use { it.readBytes() } }.getOrNull()?.let { emit(font.fileName to it) }
        }
    }.flowOn(Dispatchers.IO)

    /**
     * Puts back a font a backup carried, through the same checked write an import uses, so a failed write keeps the
     * one already there. One already here at the same size is left alone. It keeps the name the restored reader
     * setting names unless the folder refuses it; a cleaned name then takes the setting with it, so the two match.
     */
    suspend fun restore(fileName: String, bytes: ByteArray): Boolean = withIOContext {
        if (!isSupportedFontFile(fileName) || !isSfntHeader(bytes)) return@withIOContext false
        val dir = storageManager.getFontsDirectory() ?: return@withIOContext false
        // The extension check already rules out "." and "..".
        val names = listOfNotNull(
            fileName.takeIf { '/' !in it && '\\' !in it },
            validFileName(fileName),
        ).distinct()
        val stored = names.firstOrNull { dir.findFile(it)?.length() == bytes.size.toLong() }
            ?: names.firstNotNullOfOrNull { store(dir, it, bytes).getOrNull()?.fileName }
            ?: return@withIOContext false
        val family = novelPreferences.readerFontFamily()
        if (stored != fileName && family.get() == fileName) family.set(stored)
        true
    }

    suspend fun delete(font: NovelFont): Boolean = withIOContext {
        typefaces.remove(font.fileName)
        File(mirrorDir, font.fileName).delete()
        synchronized(folderLock) {
            val dir = storageManager.getFontsDirectory() ?: return@synchronized false
            // An older copy a killed store left set aside goes too, or the next listing would bring it back as the font
            dir.listFiles().orEmpty().toList().setAsideFrom(font.fileName).forEach { val _ = it.deleteFile() }
            dir.findFile(font.fileName)?.deleteFile() == true
        }
    }

    /**
     * The face for a font the user added, or null when its file has gone. Cached because a chapter
     * builds one view per few thousand characters and each would otherwise re-read the file.
     *
     * Call [warm] from a coroutine first. Reaching an unresolved font here does the storage lookup and
     * the copy on whatever thread is drawing, which for a first render is the main one.
     */
    fun typeface(fileName: String): Typeface? =
        typefaces.computeIfAbsent(fileName) { faceOf(it, mirror(it)) }.typeface

    /**
     * Resolves [family] off the caller's thread when it is a user's file, so the render that needs it finds
     * it cached. Checked against the file's [fontVersion] every time, which the WebView mode's font address
     * carries too, so a font replaced behind the reader is drawn in its new face by both renderers.
     */
    suspend fun warm(family: String) {
        if (readerFontSource(family) !is ReaderFontSource.UserFile) return
        withIOContext {
            val mirror = mirror(family)
            val cached = typefaces[family]
            // A miss is stored too: both versions are null for a font whose file has gone.
            if (cached == null || cached.version != mirror?.fontVersion()) typefaces[family] = faceOf(family, mirror)
        }
    }

    /** Whether [family] is a font the user added that can be drawn no more: its file has gone or cannot be read. */
    suspend fun isGone(family: String): Boolean {
        if (readerFontSource(family) !is ReaderFontSource.UserFile) return false
        warm(family)
        return withIOContext { typeface(family) } == null
    }

    private fun faceOf(fileName: String, mirror: File?): CachedFace {
        val face = mirror?.let { file ->
            runCatching { Typeface.createFromFile(file) }
                .onFailure { logcat(LogPriority.WARN, it) { "Unreadable reader font: $fileName" } }
                .getOrNull()
        }
        return CachedFace(face, mirror?.fontVersion())
    }

    /** The readable copy, for a caller that needs the file itself. Touches the disk, so off the main
     *  thread: the picker asks for one per font to preview each row in the face it offers. */
    suspend fun localFile(fileName: String): File? = withIOContext { mirror(fileName) }

    /**
     * The app-private copy, made on first use. A picked folder is normally a SAF tree, which has no
     * path for the framework to open, so neither renderer can read the original directly.
     */
    private fun mirror(fileName: String): File? {
        val local = File(mirrorDir, fileName)
        val source = storageManager.getFontsDirectory()?.findFile(fileName)
            ?: return local.takeIf { it.exists() && it.length() > 0 }
        // Size rather than timestamp, which a SAF provider need not report: replacing the file behind
        // the reader with a different face otherwise kept drawing the old one forever.
        if (local.exists() && local.length() > 0 && local.length() == source.length()) return local
        // Copied beside the copy and renamed into place once whole: the picker's preview and the renderer
        // can copy the same font at once, and a face read from a half-written file is a miss cached for good.
        // A fixed prefix, since Android adds the number to it unshortened and a font's name can fill the limit.
        var partial: File? = null
        return runCatching {
            val copy = File.createTempFile("font", PARTIAL_SUFFIX, mirrorDir).also { partial = it }
            source.openInputStream().use { input -> copy.outputStream().use(input::copyTo) }
            Files.move(copy.toPath(), local.toPath(), REPLACE_EXISTING, ATOMIC_MOVE)
            local
        }
            .onFailure {
                partial?.delete()
                logcat(LogPriority.WARN, it) { "Could not copy reader font: $fileName" }
            }
            .getOrNull()
    }

    /**
     * Writes the font through [replace], beside a font already of this name and in its place once whole, so a
     * failed write keeps the one the reader had. The name is made valid first, since the reader stores it and a
     * name the provider changed is one it could never resolve again.
     */
    private fun write(fileName: String, bytes: ByteArray): Result<NovelFont> {
        val dir = storageManager.getFontsDirectory() ?: return Result.failure(FontError.NoStorage)
        return store(dir, validFileName(fileName), bytes)
    }

    /** [fileName] made a valid file name with its extension kept, which shortening a long name would cut off. */
    private fun validFileName(fileName: String): String =
        validFileName(fileName.substringBeforeLast('.'), "." + fileName.substringAfterLast('.'))

    private fun store(dir: UniFile, name: String, bytes: ByteArray): Result<NovelFont> =
        runCatching {
            val stored = synchronized(folderLock) { dir.replace(context, name) { it.write(bytes) }.name } ?: name
            // The mirror and the cached face are stale the moment the file behind them changes.
            File(mirrorDir, stored).delete()
            typefaces.remove(stored)
            NovelFont(stored, fontDisplayName(stored))
        }.onFailure {
            logcat(LogPriority.WARN, it) { "Could not save reader font: $name" }
        }

    internal companion object {
        private const val CSS_URL = "https://fonts.googleapis.com/css2?family=%s:wght@400&display=swap"
        private const val CATALOGUE_URL = "https://fonts.google.com/metadata/fonts"

        // Larger than any text face; a CJK font runs to about 20 MB.
        private const val BACKUP_FONT_CAP = 32L * 1024 * 1024

        /** A copy still being written, which no font's name ends in, since a font is a TTF or an OTF. */
        const val PARTIAL_SUFFIX = ".part"
    }
}

/** One family Google Fonts offers. The category is what the picker shows under the name. */
@Serializable
data class GoogleFont(val family: String, val category: String)

@Serializable
private data class GoogleFontCatalogue(val familyMetadataList: List<GoogleFont>)

/** Why an import or a download did not produce a usable font, so the screen can say which. */
sealed class FontError : Exception() {
    data object Unreadable : FontError()
    data object UnsupportedFormat : FontError()
    data object Offline : FontError()
    data object NoStorage : FontError()
}

/** A resolved face, or the fact that there is none, with the [version] of the copy it was read from. Wrapped
 *  so a miss can live in a map that refuses null values and so it is not looked up again on every view a
 *  chapter builds. */
private class CachedFace(val typeface: Typeface?, val version: String?)

/** When a font's copy counts as replaced, for both renderers: the native face cache and the WebView's address. */
fun File.fontVersion(): String = "${length()}-${lastModified()}"
