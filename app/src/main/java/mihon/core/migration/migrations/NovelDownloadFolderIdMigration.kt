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
import reikai.storage.createNew
import reikai.storage.folderRecovering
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
 * that is not its source's id folder goes to the one source whose novel rows own it, by the database, and stays
 * put when none or several do. The migration only marks it owed; App runs [resumeRehome] after the chain at every
 * launch until a run finishes, so a root that cannot be read or a copy that fails is tried again.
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
        val run = rehome()
        if (run.moved) cache.invalidate()
        if (!run.finished) return@withIOContext
        owed.set(false)
        // The label record preview builds kept, which nothing reads any more
        preferenceStore.getString(Preference.appStateKey("novel_download_folder_labels"), "").delete()
    }

    private suspend fun rehome(): Run {
        val root = storageManager.getNovelDownloadsDirectory() ?: return Run(finished = false, moved = false)
        val listed = root.listOrNull(context) ?: return Run(finished = false, moved = false)
        val sources = novelPreferences.seenNovelSources().get().keys
        val sourceByKey = sources.associateBy(provider::sourceFolderKey)
        val homes = sourceFoldersById(listed).filterKeys { it in sourceByKey }.toMutableMap()
        val strays = listed.filter { folder ->
            val name = folder.name ?: return@filter false
            folder.isDirectory && !name.startsWith('.') && homes.values.none { it.name == name }
        }
        if (strays.isEmpty()) return Run(finished = true, moved = false)
        val owners = HashMap<String, MutableSet<String>>()
        sources.forEach { source ->
            sourceTitles.otherNovelTitles(setOf(source), NO_NOVEL).forEach { title ->
                owners.getOrPut(provider.novelDirName(title).lowercase()) { hashSetOf() } += source
            }
        }
        var finished = true
        var changed = false
        strays.forEach { stray ->
            val titles = stray.listOrNull(context)?.filter { it.isDirectory && !it.name.orEmpty().startsWith('.') }
            if (titles == null) {
                finished = false
                return@forEach
            }
            titles.forEach { title ->
                val name = title.name!!
                val owner = owners[name.lowercase()]?.singleOrNull()
                if (owner == null) {
                    logcat(LogPriority.WARN) { "Novel download ${stray.name}/$name stays: no single source owns it" }
                    return@forEach
                }
                val key = provider.sourceFolderKey(owner)
                val home = homes[key] ?: root.childFolder(provider.sourceDirName(owner))?.also {
                    homes[key] = it
                    changed = true
                }
                val twin = home?.childFolder(name)
                val carry = twin?.let { DownloadFolderMerge.merge(context, from = title, into = it) }
                if (carry?.finished != true) finished = false
                if (carry?.changed == true) changed = true
            }
            stray.parkIfSpent(context)
        }
        return Run(finished, changed)
    }

    /** This folder's subfolder [name] from a trusted listing, made by [createNew] when absent. */
    private fun UniFile.childFolder(name: String): UniFile? {
        val listed = listOrNull(context) ?: return null
        listed.folderRecovering(name)?.let { return it.takeIf { it.isDirectory } }
        return runCatching { createNew(context, name, directory = true) }
            .onFailure { logcat(LogPriority.WARN, it) { "Could not make $name in ${this.name}" } }
            .getOrNull()
    }

    private data class Run(val finished: Boolean, val moved: Boolean)

    private companion object {
        // No novel row has this id, so otherNovelTitles answers every title of the source
        const val NO_NOVEL = -1L
    }
}
