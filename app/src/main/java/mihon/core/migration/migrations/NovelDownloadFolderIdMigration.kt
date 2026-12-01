package mihon.core.migration.migrations

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadProvider
import reikai.novel.download.sourceFoldersById
import reikai.storage.folderRecovering
import reikai.storage.listOrNull
import reikai.storage.rename
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager

/**
 * One-time rename of the novel source folders preview builds named by label (`Novel Site (EN)`) to the id-first
 * name [NovelDownloadProvider] finds them by (`tachiyomi_123 (Novel Site EN)`), read from the labels those builds
 * recorded, which nothing else reads any more. A folder already named by its id needs nothing. A label two sources
 * shared stays where it is, its downloads unread, since its titles cannot be told apart by source on disk.
 */
@Inject
@ContributesIntoSet(AppScope::class)
class NovelDownloadFolderIdMigration(
    private val context: Context,
    private val preferenceStore: PreferenceStore,
    private val storageManager: StorageManager,
    private val provider: NovelDownloadProvider,
    private val cache: NovelDownloadCache,
) : Migration {
    override val version: Float = 213f

    override suspend fun invoke(migrationContext: MigrationContext): Boolean = withIOContext {
        val recorded = preferenceStore.getString(Preference.appStateKey("novel_download_folder_labels"), "")
        val labels = runCatching { Json.decodeFromString<Map<String, String>>(recorded.get()) }.getOrDefault(emptyMap())
        val renamed = labels.isEmpty() || renameLabelFolders(labels)
        recorded.delete()
        // The saved index keys each source by the folder name it was scanned under
        cache.invalidate()
        renamed
    }

    private fun renameLabelFolders(labels: Map<String, String>): Boolean {
        val listed = storageManager.getNovelDownloadsDirectory()?.listOrNull(context) ?: return false
        val byId = sourceFoldersById(listed)
        labels.forEach { (source, label) ->
            val name = provider.folderName(label)
            val folder = listed.folderRecovering(name)?.takeIf { it.isDirectory } ?: return@forEach
            if (byId[provider.sourceFolderKey(source)]?.name == folder.name) return@forEach
            val shared = labels.any { (other, otherLabel) ->
                other != source && provider.folderName(otherLabel).equals(name, ignoreCase = true)
            }
            if (shared) {
                logcat(LogPriority.WARN) { "Novel download folder $name stays: more than one source used it" }
                return@forEach
            }
            if (!folder.rename(provider.sourceDirName(source))) {
                logcat(LogPriority.ERROR) { "Could not rename novel download folder $name" }
            }
        }
        return true
    }
}
