package mihon.core.migration.migrations

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import reikai.data.dedupe.DownloadFolderMerge
import reikai.domain.novel.LnSourceIdentity
import reikai.domain.novel.NovelPreferences
import reikai.domain.source.SourceTitlesRepository
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadProvider
import reikai.novel.download.sourceFoldersById
import reikai.novel.source.isNovelAppSourceId
import reikai.storage.listOrNull
import reikai.storage.parkIfSpent
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager

/**
 * Re-homes novel downloads into the id-first folders [NovelDownloadProvider] reads, from what preview builds left:
 * a second folder for one id, and source folders named by label. Each goes by its own identity: a second folder
 * to its id's source, a label folder to the seen source whose old label (or recorded label) it carries. A label
 * several sources shared is split by which of those sources' novel rows own each title; nothing is ever guessed
 * from rows across all sources. What cannot be placed stays where it is, logged. The migration only marks the run
 * owed; App runs [resumeRehome] after the chain at every launch while a listing the run needed failed.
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

    // The labels preview builds recorded once a folder had moved, which some of them never wrote
    private val recordedLabels = preferenceStore.getString(Preference.appStateKey("novel_download_folder_labels"), "")

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        owed.set(true)
        return true
    }

    suspend fun resumeRehome() = withIOContext {
        if (!owed.get()) return@withIOContext
        val run = Run()
        rehome(run)
        if (run.changed) cache.invalidate()
        if (run.unreadable) return@withIOContext
        owed.set(false)
        recordedLabels.delete()
    }

    private suspend fun rehome(run: Run) {
        val listed = storageManager.getNovelDownloadsDirectory()?.listOrNull(context)
        if (listed == null) {
            run.unreadable = true
            return
        }
        val titlesBySource = sourceTitles.novelTitlesBySource()
        val seen = novelPreferences.seenNovelSources().get()
        val sourceByKey = (titlesBySource.keys + seen.keys).associateBy(provider::sourceFolderKey)
        val homes = sourceFoldersById(listed)
        val recorded = runCatching { Json.decodeFromString<Map<String, String>>(recordedLabels.get()) }
            .getOrDefault(emptyMap())
        listed.filter { it.isDirectory && !it.name.isNullOrBlank() && !it.name!!.startsWith('.') }.forEach { folder ->
            val name = folder.name!!
            val key = name.substringBefore(" (")
            val idSource = sourceByKey[key]
            if (idSource != null) {
                // A second folder for a known id, whatever its rows say
                if (homes[key]?.name != name) moveAll(run, folder, idSource)
                return@forEach
            }
            val candidates = seen.keys.filter { source ->
                labelFolderNames(source, seen.getValue(source), recorded[source]).any { it.equals(name, true) }
            }
            when (candidates.size) {
                0 -> logcat(LogPriority.WARN) { "Novel download folder $name stays: no source's label names it" }
                1 -> moveAll(run, folder, candidates.single())
                else -> splitByRows(run, folder, candidates.associateWith { titlesBySource[it].orEmpty() })
            }
        }
    }

    private fun moveAll(run: Run, folder: UniFile, source: String) {
        val titles = run.titlesOf(folder) ?: return
        titles.forEach { title -> moveTitle(run, title, source, title.name!!) }
        folder.parkIfSpent(context)
    }

    /** A label two or more sources shared: each title goes to the one of them whose novel rows own it. */
    private fun splitByRows(run: Run, folder: UniFile, candidates: Map<String, List<String>>) {
        val titles = run.titlesOf(folder) ?: return
        titles.forEach { title ->
            val owned = candidates.mapNotNull { (source, rows) ->
                rows.map(provider::novelDirName).find { it.equals(title.name, ignoreCase = true) }?.let { source to it }
            }.singleOrNull()
            if (owned == null) {
                logcat(LogPriority.WARN) { "Novel download ${folder.name}/${title.name} stays: no single owner" }
                return@forEach
            }
            moveTitle(run, title, owned.first, owned.second)
        }
        folder.parkIfSpent(context)
    }

    private fun moveTitle(run: Run, title: UniFile, source: String, dirName: String) {
        val twin = provider.novelDir(source, dirName)
        if (twin == null || twin.listOrNull(context) == null || title.listOrNull(context) == null) {
            run.unreadable = true
            return
        }
        val carry = DownloadFolderMerge.merge(context, from = title, into = twin)
        if (carry.changed) run.changed = true
        if (!carry.finished) logcat(LogPriority.WARN) { "Novel download ${title.name} was not all moved" }
    }

    /** The names a folder preview builds labelled for [source] can have, under either non-ASCII setting. */
    private fun labelFolderNames(source: String, identity: LnSourceIdentity, recorded: String?): Set<String> {
        val name = identity.name.takeIf { it.isNotBlank() && it != source }
        val label = when {
            isNovelAppSourceId(source) && name != null ->
                identity.lang?.takeIf { it.isNotBlank() }?.let { "$name (${it.uppercase()})" } ?: name
            name != null -> "$source ($name)"
            else -> source
        }
        return listOfNotNull(label, recorded).flatMapTo(HashSet()) { raw ->
            listOf(false, true).map { DiskUtil.buildValidFilename(raw, disallowNonAscii = it) }
        }
    }

    private inner class Run {
        var changed = false

        // A listing the run needed failed, so it is owed again at the next launch
        var unreadable = false

        fun titlesOf(folder: UniFile): List<UniFile>? {
            val listed = folder.listOrNull(context)
            if (listed == null) unreadable = true
            return listed?.filter { it.isDirectory && !it.name.isNullOrBlank() && !it.name!!.startsWith('.') }
        }
    }
}
