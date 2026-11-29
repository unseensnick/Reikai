package reikai.data.backup

import android.content.Context
import android.net.Uri
import androidx.core.net.toFile
import androidx.core.net.toUri
import androidx.work.WorkInfo
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreWorker
import eu.kanade.tachiyomi.util.system.workManager
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import reikai.domain.download.hasRoomToCopy
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withIOContext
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

    /** Deletes [uri] when it is a copy made here; any other file is the user's. */
    fun discard(uri: Uri) {
        if (uri.scheme == "file" && uri.toFile().parentFile == directory) uri.toFile().delete()
    }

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
        private const val SPACE_CHECK_INTERVAL = 4L shl 20

        /**
         * Whether a restore that ended, [stopped] or not, is done with its staged copy: WorkManager runs one
         * the system stopped again from the same file, so only a run that finished or the user cancelled is.
         */
        fun runIsOver(stopped: Boolean, stopReason: Int): Boolean =
            !stopped || stopReason == WorkInfo.STOP_REASON_CANCELLED_BY_APP
    }
}
