package eu.kanade.tachiyomi.data.download

import android.content.Context
import androidx.core.content.edit
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import mihon.core.migration.Migrator
import reikai.data.recovery.DatabaseRecovery
import reikai.domain.download.QueuedChapter
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import java.util.concurrent.ConcurrentHashMap

/**
 * This class is used to persist active downloads across application restarts.
 */
@Inject
@SingleIn(AppScope::class)
class DownloadStore(
    context: Context,
    private val sourceManager: SourceManager,
    private val json: Json,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
) {

    /**
     * Preference file where active downloads are stored.
     */
    // RK: chapter ids from an earlier database cannot authorize a download or deletion.
    private val preferences by lazy {
        context.getSharedPreferences(DatabaseRecovery.queueStore("active_downloads"), Context.MODE_PRIVATE)
    }

    /**
     * Counter used to keep the queue order.
     */
    private var counter = 0

    // RK --> the rows written or removed since a restore began reading. Each process numbers from 0, so a chapter
    // queued again can save the bytes it was saved with, which a comparison of values reads as untouched.
    private val touched = ConcurrentHashMap.newKeySet<String>()
    // RK <--

    /**
     * Adds a list of downloads to the store.
     *
     * @param downloads the list of downloads to add.
     */
    fun addAll(downloads: List<Download>) {
        preferences.edit {
            downloads.forEach { putString(getKey(it), serialize(it)) }
        }
        downloads.forEach { touched += getKey(it) } // RK
    }

    /**
     * Removes a download from the store.
     *
     * @param download the download to remove.
     */
    fun remove(download: Download) {
        preferences.edit {
            remove(getKey(download))
        }
        touched += getKey(download) // RK
    }

    /**
     * Removes a list of downloads from the store.
     *
     * @param downloads the download to remove.
     */
    fun removeAll(downloads: List<Download>) {
        preferences.edit {
            downloads.forEach { remove(getKey(it)) }
        }
        downloads.forEach { touched += getKey(it) } // RK
    }

    /**
     * Removes all the downloads from the store.
     */
    fun clear() {
        touched += preferences.all.keys // RK
        preferences.edit {
            clear()
        }
    }

    /**
     * Returns the preference's key for the given download.
     *
     * @param download the download.
     */
    private fun getKey(download: Download): String {
        return download.chapter.id.toString()
    }

    /**
     * Returns the list of downloads to restore. It should be called in a background thread.
     */
    suspend fun restore(): List<Download> {
        // RK: MergedDuplicateDownloads re-points this queue in a migration, which runs beside this
        val _ = Migrator.await()
        touched.clear() // RK
        val read = preferences.all.filterValues { it is String } // RK: see the end
        val objs = read // RK
            .mapNotNull { it.value as? String }
            .mapNotNull { deserialize(it) }
            .sortedBy { it.order }

        val downloads = mutableListOf<Download>()
        if (objs.isNotEmpty()) {
            val cachedManga = mutableMapOf<Long, Manga?>()
            for ((mangaId, chapterId) in objs) {
                val manga = cachedManga.getOrPut(mangaId) {
                    getManga.await(mangaId)
                } ?: continue
                val source = sourceManager.get(manga.source) as? HttpSource ?: continue
                val chapter = getChapter.await(chapterId) ?: continue
                downloads.add(Download(source, manga, chapter))
            }
        }

        // RK --> where upstream clears the store: drop only the rows read above that are still saved as
        // read, and restore only those. A chapter queued while this ran keeps the row it saved, and one
        // cancelled meanwhile stays out, as the novel queue does. The kept ones are added again at once.
        val saved = preferences.all
        val unchanged = read.filter { (key, value) -> key !in touched && saved[key] == value }.keys
        preferences.edit { unchanged.forEach { remove(it) } }
        return downloads.filter { getKey(it) in unchanged }
        // RK <--
    }

    // RK --> A refresh can rename the series, or rename or move a failed download.
    // The caller verifies any address change.
    internal suspend fun retitled(download: Download): Download? {
        val old = download.chapter
        val current = getChapter.await(old.id) ?: return null
        val manga = getManga.await(download.manga.id)?.takeIf { it.source == download.manga.source } ?: return null
        if (current.mangaId != manga.id ||
            (
                manga.title == download.manga.title && current.url == old.url && current.name == old.name &&
                    current.scanlator == old.scanlator
                )
        ) {
            return null
        }
        return download.copy(manga = manga, chapter = current).also { it.status = Download.State.QUEUE }
    }
    // RK <--

    // RK --> the saved rows as they are, for MergedDuplicateDownloads to re-point after the upgrade's dedupe
    fun persisted(): List<QueuedChapter> = preferences.all.values
        .mapNotNull { (it as? String)?.let(::deserialize) }
        .map { QueuedChapter(it.mangaId, it.chapterId, it.order) }

    fun replacePersisted(removed: List<QueuedChapter>, rows: List<QueuedChapter>) {
        preferences.edit {
            removed.forEach { remove(it.chapterId.toString()) }
            rows.forEach {
                putString(
                    it.chapterId.toString(),
                    json.encodeToString(DownloadObject(it.entryId, it.chapterId, it.order)),
                )
            }
        }
    }
    // RK <--

    /**
     * Converts a download to a string.
     *
     * @param download the download to serialize.
     */
    private fun serialize(download: Download): String {
        val obj = DownloadObject(download.manga.id, download.chapter.id, counter++)
        return json.encodeToString(obj)
    }

    /**
     * Restore a download from a string.
     *
     * @param string the download as string.
     */
    private fun deserialize(string: String): DownloadObject? {
        return try {
            json.decodeFromString<DownloadObject>(string)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Class used for download serialization
 *
 * @param mangaId the id of the manga.
 * @param chapterId the id of the chapter.
 * @param order the order of the download in the queue.
 */
@Serializable
private data class DownloadObject(val mangaId: Long, val chapterId: Long, val order: Int)
