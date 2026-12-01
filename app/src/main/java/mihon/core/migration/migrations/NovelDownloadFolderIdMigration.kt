package mihon.core.migration.migrations

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import logcat.LogPriority
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import reikai.data.dedupe.DownloadFolderMerge
import reikai.domain.novel.NovelPreferences
import reikai.domain.source.SourceTitlesRepository
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadProvider
import reikai.novel.download.sourceFoldersById
import reikai.storage.listOrNull
import reikai.storage.parkIfSpent
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager

/**
 * Re-homes novel downloads into the id-first folders [NovelDownloadProvider] reads: preview builds named source
 * folders by label, some without recording which, and could leave two folders for one id. Each title in a folder
 * that is not a known source's id folder goes to the one source whose novel rows own it, by the database, and
 * stays put, logged, when none or several do. The migration only marks it owed; App runs [resumeRehome] after the
 * chain at every launch, and the mark stays only while the root cannot be listed: a title a run leaves (a failed
 * copy, the free-space floor) stays where it is, logged, and a restore owes the run again.
 */
@Inject
@ContributesIntoSet(AppScope::class)
class NovelDownloadFolderIdMigration(
    private val context: Context,
    private val preferenceStore: PreferenceStore,
    private val novelPreferences: NovelPreferences,
    private val storageManager: StorageManager,
    private val provider: NovelDownloadProvider,
    private val cache: NovelDownloadCache,
    private val sourceTitles: SourceTitlesRepository,
) : Migration {
    override val version: Float = 213f

    private val owed = novelPreferences.novelDownloadRehomeOwed()

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        owed.set(true)
        return true
    }

    suspend fun resumeRehome() = withIOContext {
        if (!owed.get()) return@withIOContext
        val changed = rehome() ?: return@withIOContext
        if (changed) cache.invalidate()
        owed.set(false)
        // The label record preview builds kept, which nothing reads any more
        preferenceStore.getString(Preference.appStateKey("novel_download_folder_labels"), "").delete()
    }

    /** Whether anything moved, or null when the root cannot be listed. */
    private suspend fun rehome(): Boolean? {
        val root = storageManager.getNovelDownloadsDirectory() ?: return null
        val listed = root.listOrNull(context) ?: return null
        val titlesBySource = sourceTitles.novelTitlesBySource()
        val knownKeys = (titlesBySource.keys + novelPreferences.seenNovelSources().get().keys)
            .mapTo(HashSet(), provider::sourceFolderKey)
        val strays = listed.filter { folder ->
            val name = folder.name ?: return@filter false
            folder.isDirectory && !name.startsWith('.') && name.substringBefore(" (") !in knownKeys
        } + secondFoldersForOneId(listed, knownKeys)
        if (strays.isEmpty()) return false
        // Each title's folder name, to the sources owning it with the name each source's row gives it
        val owners = HashMap<String, MutableMap<String, String>>()
        titlesBySource.forEach { (source, titles) ->
            titles.forEach { title ->
                val dirName = provider.novelDirName(title)
                owners.getOrPut(dirName.lowercase()) { hashMapOf() }[source] = dirName
            }
        }
        var changed = false
        strays.forEach { stray ->
            val titles = stray.listOrNull(context)?.filter { it.isDirectory && !it.name.orEmpty().startsWith('.') }
            if (titles == null) {
                logcat(LogPriority.WARN) { "Novel download folder ${stray.name} stays: it could not be listed" }
                return@forEach
            }
            titles.forEach { title ->
                val owned = owners[title.name!!.lowercase()]?.entries?.singleOrNull()
                if (owned == null) {
                    logcat(LogPriority.WARN) { "Novel download ${stray.name}/${title.name} stays: no single owner" }
                    return@forEach
                }
                val twin = provider.novelDir(owned.key, owned.value)
                val carry = twin?.let { DownloadFolderMerge.merge(context, from = title, into = it) }
                if (carry?.changed == true) changed = true
                if (carry?.finished != true) {
                    logcat(LogPriority.WARN) { "Novel download ${stray.name}/${title.name} was not all moved" }
                }
            }
            stray.parkIfSpent(context)
        }
        return changed
    }

    /** Every folder for a known id but the one the provider reads, which is the bare one when it exists. */
    private fun secondFoldersForOneId(listed: List<UniFile>, knownKeys: Set<String>) =
        sourceFoldersById(listed).filterKeys { it in knownKeys }.let { homes ->
            listed.filter { folder ->
                val name = folder.name ?: return@filter false
                val key = name.substringBefore(" (")
                folder.isDirectory && key in homes && homes.getValue(key).name != name
            }
        }
}
