package reikai.translate

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import logcat.LogPriority
import reikai.data.recovery.DatabaseRecovery
import reikai.util.writeTextWhole
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import java.io.File

/** The background queue in the app's files folder (not its cache, which Android may clear), as Tsundoku keeps it. */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationQueueFile(context: Context) : TranslationQueueStore {

    // Queued ids and consent to charge apply only to the database that recorded them.
    private val file by lazy { File(context.filesDir, DatabaseRecovery.queueStore("translation_queue.json")) }
    private val serializer = ListSerializer(QueueEntry.serializer())
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun load(): List<QueueEntry>? = withIOContext {
        if (!file.exists()) return@withIOContext emptyList()
        // A read that failed may pass (a storage hiccup): the file stays, and nothing is saved over it until it is read
        val text = try {
            file.readText()
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "The saved translation queue could not be read" }
            return@withIOContext null
        }
        val entries = try {
            json.parseToJsonElement(text).jsonArray
        } catch (e: Exception) {
            // Read whole but no queue: kept aside for a look, so the queue starts again without writing over it
            logcat(LogPriority.WARN, e) { "The saved translation queue is corrupt and was set aside" }
            val aside = File(file.parentFile, DatabaseRecovery.queueStore(SET_ASIDE))
            // One set aside before goes, or the rename would fail for good and the queue never load
            val _ = aside.delete()
            return@withIOContext if (file.renameTo(aside)) emptyList() else null
        }
        // Entry by entry, so one this version cannot read (a type a later one added) costs only itself
        entries.mapNotNull { entry ->
            try {
                json.decodeFromJsonElement(QueueEntry.serializer(), entry)
            } catch (e: SerializationException) {
                logcat(LogPriority.WARN, e) { "A saved translation queue entry could not be read" }
                null
            }
        }
    }

    override suspend fun save(entries: List<QueueEntry>): Boolean = withIOContext {
        try {
            // Whole or not at all, since a cut-off file reads as an empty queue
            if (entries.isEmpty()) {
                file.delete() || !file.exists()
            } else {
                file.writeTextWhole(json.encodeToString(serializer, entries))
                true
            }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "The translation queue could not be saved" }
            false
        }
    }

    private companion object {
        const val SET_ASIDE = "translation_queue.unreadable.json"
    }
}
