package reikai.translate.page.model

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import reikai.translate.mlkit.OnDeviceState
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.time.Duration

/**
 * The page models on this device: each fetched from its [ModelFile.url] into a part file, checked against its hash as
 * it streams, and moved into place only whole and matching, so a file in [dir] under a model's name is always that
 * model.
 */
class ModelDownloader(
    // Asked for only when a file is fetched, so checking what is on the device never builds the network stack
    private val client: () -> OkHttpClient,
    private val dir: File,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {

    fun fileOf(model: ModelFile) = File(dir, model.fileName)

    // Every write below goes through it, so it is never behind the folder however a download ends
    private val onDevice = OnDeviceState { withContext(io) { list() } }

    /** The folder as listed now, then after each change made here. */
    val listings: Flow<FolderListing> get() = onDevice.changes

    /** The folder as last listed, listed here on the caller's thread the first time only. */
    fun listing(): FolderListing = onDevice.value ?: list().also(onDevice::seed)

    private fun list() = FolderListing(dir.listFiles().orEmpty().associate { it.name to it.length() })

    // Held from a file's first byte written to its rename, and by deleteAll, so a delete never meets a file mid-move
    private val writing = Mutex()

    /**
     * Deletes every file in the models' folder, after any file a download is writing has landed or been dropped;
     * false when one could not be deleted.
     */
    suspend fun deleteAll(): Boolean = onDevice.changing {
        writing.withLock { dir.listFiles().orEmpty().map { it.delete() }.all { it } }
    }

    /** Deletes each file in the models' folder that is none of [listed], nor a part of one: a model since dropped. */
    suspend fun dropUnlisted(listed: Collection<ModelFile>) = onDevice.changing {
        writing.withLock {
            val names = listed.map { it.fileName }.toSet()
            dir.listFiles().orEmpty().filter { it.name.removeSuffix(PART) !in names }.forEach { it.delete() }
        }
    }

    /** The bytes still to fetch for [models]. */
    fun missingBytes(models: Collection<ModelFile>): Long = listing().missingBytes(models)

    // Read from the disk itself, not the listing, since a fetch decides from it what to write
    private fun has(model: ModelFile) = fileOf(model).length() == model.bytes

    /**
     * Fetches each of [models] not on the device, reporting bytes done of the total as they arrive. False when any
     * could not be fetched whole and matching; the ones that were stay.
     */
    suspend fun fetch(models: Collection<ModelFile>, progress: (done: Long, total: Long) -> Unit = { _, _ -> }) =
        withContext(io) {
            dir.mkdirs()
            val missing = models.filterNot(::has).distinct()
            val total = missing.sumOf { it.bytes }
            var done = 0L
            missing.map { model ->
                val part = File(dir, model.fileName + PART)
                var kept = false
                // One model at a time, so a model that landed is seen while the rest still download
                onDevice.changing {
                    writing.withLock {
                        try {
                            val matches = try {
                                download(model, part) {
                                    done += it
                                    progress(done, total)
                                }
                            } catch (e: IOException) {
                                false
                            }
                            // Cancelled once the last byte came in (Delete stopping it), it puts no model back
                            currentCoroutineContext().ensureActive()
                            kept = matches && part.renameTo(fileOf(model))
                        } finally {
                            // A cancelled download too, or a part file as large as its model stays behind
                            if (!kept) part.delete()
                        }
                    }
                }
                kept
            }.all { it }
        }

    private suspend fun download(model: ModelFile, part: File, read: (Int) -> Unit): Boolean = coroutineScope {
        val request = Request.Builder().url(model.url).cacheControl(NO_STORE).build()
        // The shared client ends any call at two minutes, which a large model on a slow connection outlasts. Its read
        // timeout stays, so a connection gone quiet still ends
        val call = client().newBuilder().callTimeout(Duration.ZERO).build().newCall(request)
        // A read waiting on a quiet connection sees no cancellation, so the call is cancelled with the download
        val cancelling = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            receive(call, model, part, read)
        } finally {
            cancelling.cancel()
        }
    }

    private suspend fun receive(call: Call, model: ModelFile, part: File, read: (Int) -> Unit): Boolean {
        call.execute().use { response ->
            if (!response.isSuccessful) return false
            val digest = MessageDigest.getInstance("SHA-256")
            part.outputStream().use { out ->
                response.body.byteStream().use { input ->
                    val buffer = ByteArray(BUFFER)
                    var left = model.bytes
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        // One byte past the model's size is asked for, so a server that keeps sending is caught there
                        val n = input.read(buffer, 0, minOf(BUFFER.toLong(), left + 1).toInt())
                        if (n < 0) break
                        if (n > left) return false
                        left -= n
                        digest.update(buffer, 0, n)
                        out.write(buffer, 0, n)
                        read(n)
                    }
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) } == model.sha256
        }
    }

    private companion object {
        const val PART = ".part"
        const val BUFFER = 64 * 1024

        // The shared client's HTTP cache holds 5 MiB, so a model copied into it would push everything else out
        val NO_STORE = CacheControl.Builder().noStore().build()
    }
}

/** The models' folder as listed: each file's length by name, a download's part file included. */
data class FolderListing(private val lengths: Map<String, Long>) {
    val bytes: Long get() = lengths.values.sum()

    fun has(model: ModelFile) = lengths[model.fileName] == model.bytes

    fun missingBytes(models: Collection<ModelFile>): Long = models.filterNot(::has).sumOf { it.bytes }
}
