package reikai.data.backup

import android.content.Context
import android.net.Uri
import androidx.core.net.toFile
import androidx.core.net.toUri
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreWorker
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import logcat.LogPriority
import reikai.domain.download.hasRoomToCopy
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/**
 * The app's own copies of the files a restore reads, in storage the system never clears. A restart
 * replays the restore from its file, and by then the app may no longer be allowed to read the one the
 * user picked, so the restore only ever reads a copy made here.
 */
@Inject
class StagedRestoreFiles(private val context: Context) {

    private val directory get() = File(context.noBackupFilesDir, DIRECTORY)

    /** Copies [uri] here, first deleting the copies of any screen that never started its restore. */
    suspend fun stage(uri: Uri): Uri = withIOContext {
        if (!BackupRestoreWorker.isPending(context.workManager)) directory.listFiles()?.forEach(File::delete)
        val target = newFile()
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException(context.stringResource(MR.strings.invalid_backup_file_unreadable))
            input.use { source -> target.outputStream().buffered().use { copyStaged(source, it, target) } }
            target.toUri()
        } catch (e: Throwable) {
            withContext(NonCancellable) { target.delete() }
            throw e
        }
    }

    /** A new file here, for a restore file the app writes itself. */
    fun newFile(): File = File(directory.apply { mkdirs() }, "${UUID.randomUUID()}.tachibk")

    /** Deletes [uri] when it is a copy made here, with the repos kept beside it; any other file is the user's. */
    fun discard(uri: Uri) {
        if (!isStaged(uri)) return
        uri.toFile().delete()
        trustedFile(uri).delete()
    }

    /**
     * Keeps the repos the user trusted beside the staged [uri] for its restore to read: WorkManager's input
     * holds 10 KB, which a backup listing some 55 repos overflows, and a backup can be anyone's file.
     */
    fun keepTrusted(uri: Uri, trusted: ApprovedRepos) {
        try {
            trustedFile(uri).writeText(Json.encodeToString(trusted))
        } catch (e: IOException) {
            // The restore still starts rather than never starting at all; half a file is left for it to report.
            logcat(LogPriority.ERROR, e) { "Could not keep the trusted repos for the restore" }
        }
    }

    /**
     * The repos kept for the staged [uri], empty where the user trusted none and null where they cannot be read. A
     * restore Reikai 0.5.x queued carries them in its own
     * input instead, as [queuedInput].
     */
    fun trustedFor(uri: Uri, queuedInput: String?): ApprovedRepos? {
        if (queuedInput != null) return Json.decodeFromString(queuedInput)
        val file = uri.takeIf(::isStaged)?.let(::trustedFile)?.takeIf { it.exists() } ?: return ApprovedRepos()
        return try {
            Json.decodeFromString(file.readText())
        } catch (e: Exception) {
            // A full disk can leave half a file, and the library must not go unrestored over it
            logcat(LogPriority.ERROR, e) { "Could not read the trusted repos for the restore" }
            null
        }
    }

    private fun isStaged(uri: Uri) = uri.scheme == "file" && uri.toFile().parentFile == directory

    private fun trustedFile(uri: Uri) = File(uri.toFile().path + TRUSTED_SUFFIX)

    private suspend fun copyStaged(input: InputStream, output: OutputStream, target: File) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var copied = 0L
        var nextSpaceCheck = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) return
            if (copied >= nextSpaceCheck) {
                if (!hasRoomToCopy(target.parentFile!!.usableSpace, SPACE_CHECK_INTERVAL)) {
                    throw IOException(context.stringResource(MR.strings.restore_not_enough_space))
                }
                nextSpaceCheck = copied + SPACE_CHECK_INTERVAL
            }
            output.write(buffer, 0, count)
            copied += count
        }
    }

    companion object {
        private const val DIRECTORY = "staged-restore"
        private const val TRUSTED_SUFFIX = ".trusted.json"
        private const val SPACE_CHECK_INTERVAL = 4L shl 20
    }
}
