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
import reikai.storage.recoverInFlightRenames
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.storage.service.StorageManager

/**
 * Re-homes novel downloads into the id-first folders [NovelDownloadProvider] reads, from what preview builds left:
 * a second folder for one id, and source folders named by label. Each goes by its own identity: a second folder
 * to its id's source, a label folder to the seen source whose old label (or recorded label) it carries. A label
 * several sources shared goes, title by title, to every one of them whose novel rows own it; nothing is guessed
 * from rows across all sources, and what no rule places stays, logged. The migration only marks the run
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
        val listed = storageManager.getNovelDownloadsDirectory()?.listOrNull(context)?.let(::recoverInFlightRenames)
        if (listed == null) {
            run.unreadable = true
            return
        }
        val seen = novelPreferences.seenNovelSources().get()
        val seenByKey = seen.keys.associateBy(provider::sourceFolderKey)
        // Read only when a folder needs them, since most installs hold nothing but id folders of seen sources
        var rows: Map<String, List<String>>? = null
        suspend fun rows() = rows ?: sourceTitles.novelTitlesBySource().also { rows = it }
        val homes = sourceFoldersById(listed)
        val recorded = runCatching { Json.decodeFromString<Map<String, String>>(recordedLabels.get()) }
            .getOrDefault(emptyMap())
        listed.filter { it.isDirectory && !it.name.isNullOrBlank() && !it.name!!.startsWith('.') }.forEach { folder ->
            val name = folder.name!!
            val key = name.substringBefore(" (")
            val isHome = homes[key]?.name == name
            // A label first: an app catalogue's `Name (LANG)` can start with a plugin's id
            val candidates = seen.keys.filter { source ->
                labelFolderNames(source, seen.getValue(source), recorded[source]).any { it.equals(name, true) }
            }
            when {
                // A plugin's own `id (Name)` folder carries its label too
                candidates.size == 1 && isHome && seenByKey[key] == candidates.single() -> Unit
                candidates.size == 1 -> moveAll(run, folder, candidates.single())
                candidates.size > 1 -> splitByRows(run, folder, candidates.associateWith { rows()[it].orEmpty() })
                // A bare name is a home whoever's it is, since the bare folder of an id wins
                " (" !in name -> Unit
                else -> {
                    val idSource = seenByKey[key] ?: rows().keys.find { provider.sourceFolderKey(it) == key }
                    when {
                        // A second folder for a known id, whatever its rows say
                        idSource != null -> if (!isHome) moveAll(run, folder, idSource)
                        else -> logcat(LogPriority.WARN) { "Novel download folder $name stays: no label names it" }
                    }
                }
            }
        }
    }

    /** Every title of [folder] to [source]: by renaming the folder when [source] has none yet, else by merging. */
    private fun moveAll(run: Run, folder: UniFile, source: String) {
        if (provider.adoptAsSourceDir(folder, source)) {
            run.changed = true
            return
        }
        val titles = run.titlesOf(folder) ?: return
        titles.forEach { title -> moveTitle(run, title, listOf(source to title.name!!)) }
        folder.parkIfSpent(context)
    }

    /**
     * A label two or more sources shared: each title goes to every one of them whose novel rows own it, as the
     * shared folder showed it under each, and stays, logged, when none does.
     */
    private fun splitByRows(run: Run, folder: UniFile, candidates: Map<String, List<String>>) {
        val titles = run.titlesOf(folder) ?: return
        titles.forEach { title ->
            val owners = candidates.mapNotNull { (source, rows) ->
                rows.map(provider::novelDirName).find { it.equals(title.name, ignoreCase = true) }?.let { source to it }
            }
            if (owners.isEmpty()) {
                logcat(LogPriority.WARN) {
                    "Novel download ${folder.name}/${title.name} stays: none of its sources own it"
                }
                return@forEach
            }
            moveTitle(run, title, owners)
        }
        folder.parkIfSpent(context)
    }

    /** [title] copied into each of [owners]' folders but the last, then moved into the last. */
    private fun moveTitle(run: Run, title: UniFile, owners: List<Pair<String, String>>) {
        owners.forEachIndexed { index, (source, dirName) ->
            val twin = provider.novelDir(source, dirName)
            if (twin == null || twin.listOrNull(context) == null || title.listOrNull(context) == null) {
                run.unreadable = true
                return
            }
            // Copied into every owner but the last, which takes the chapters themselves
            val copyOnly = index < owners.lastIndex
            val carry = DownloadFolderMerge.merge(context, from = title, into = twin, keepFrom = copyOnly)
            if (carry.changed) run.changed = true
            if (!carry.finished) logcat(LogPriority.WARN) { "Novel download ${title.name} was not all moved" }
        }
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
