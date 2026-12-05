package reikai.novel.translate

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import logcat.LogPriority
import reikai.util.writeTextWhole
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import java.io.File

/** The background queue in the app's files folder (not its cache, which Android may clear), as Tsundoku keeps it. */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationQueueFile(context: Context) : TranslationQueueStore {

    private val file = File(context.filesDir, "translation_queue.json")
    private val serializer = ListSerializer(TranslationTask.serializer())
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun load(): List<TranslationTask> = withIOContext {
        try {
            if (file.exists()) json.decodeFromString(serializer, file.readText()) else emptyList()
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "The saved translation queue could not be read" }
            emptyList()
        }
    }

    override suspend fun save(tasks: List<TranslationTask>) = withIOContext {
        try {
            // Whole or not at all, since a cut-off file reads as an empty queue
            if (tasks.isEmpty()) file.delete() else file.writeTextWhole(json.encodeToString(serializer, tasks))
            Unit
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "The translation queue could not be saved" }
        }
    }
}
