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
 * Re-homes novel downloads into the id-first folders [NovelDownloadProvider] reads, from what preview builds left,
 * by the folder's own name and only where it names exactly one source; anything ambiguous stays, logged. A label
 * waits while a source with novel rows is unseen, since its label is unknown. Each mark
 * ([NovelPreferences.markDownloadRehomeOwed]) owes a run, which App starts after the chain at every launch; a run
 * settles the marks it began with unless a listing it needed failed. Rules: docs/dev/subsystems/downloads.md.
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

    // The labels preview builds recorded once a folder had moved, which some of them never wrote
    private val recordedLabels = preferenceStore.getString(Preference.appStateKey("novel_download_folder_labels"), "")

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        novelPreferences.markDownloadRehomeOwed()
        return true
    }

    suspend fun resumeRehome() = withIOContext {
        val marks = novelPreferences.novelDownloadRehomeMarks().get()
        if (marks == 0) return@withIOContext
        val run = Run()
        rehome(run)
        if (run.changed) cache.invalidate()
        if (run.unreadable) return@withIOContext
        novelPreferences.settleDownloadRehome(marks)
        recordedLabels.delete()
    }

    private suspend fun rehome(run: Run) {
        val listed = storageManager.getNovelDownloadsDirectory()?.listOrNull(context)?.let(::recoverInFlightRenames)
        if (listed == null) {
            run.unreadable = true
            return
        }
        val seen = novelPreferences.seenNovelSources().get()
        val recorded = runCatching { Json.decodeFromString<Map<String, String>>(recordedLabels.get()) }
            .getOrDefault(emptyMap())
        val labels = seen.mapValues { (source, identity) -> labelFolderNames(source, identity, recorded[source]) }
        val homes = sourceFoldersById(listed)
        // Read only once a label is to be placed
        var whole: Boolean? = null
        suspend fun seenIsWhole() = whole ?: seen.keys.containsAll(sourceTitles.novelSources())
            .also { whole = it }
        listed.filter { it.isDirectory && !it.name.isNullOrBlank() && !it.name!!.startsWith('.') }.forEach { folder ->
            val name = folder.name!!
            val key = name.substringBefore(" (")
            val isPrimary = homes[key]?.name == name
            val named = seen.keys.filter { source -> labels.getValue(source).any { it.equals(name, true) } }
            val keyed = seen.keys.filter { provider.sourceFolderKey(it).equals(key, ignoreCase = true) }
            when {
                // A name nothing else claims: a bare one is an unknown source's home
                named.isEmpty() && keyed.isEmpty() ->
                    if (" (" in
                        name
                    ) {
                        logcat(LogPriority.WARN) { "Novel download folder $name stays: no source names it" }
                    }
                // A source's own folder under a name it had before
                named.isEmpty() && keyed.size == 1 && isPrimary -> Unit
                named.size == 1 && (keyed.isEmpty() || keyed == named) -> {
                    val source = named.single()
                    when {
                        provider.sourceFolderKey(source) == key -> if (!isPrimary) moveAll(run, folder, source)
                        seenIsWhole() -> moveAll(run, folder, source)
                        else -> logcat(LogPriority.WARN) { "Novel download folder $name stays: a source is unseen" }
                    }
                }
                else -> logcat(LogPriority.WARN) { "Novel download folder $name stays: more than one source names it" }
            }
        }
    }

    /** Every title of [folder] to [source]: by renaming the folder when [source] has none yet, else by merging. */
    private fun moveAll(run: Run, folder: UniFile, source: String) {
        if (provider.adoptAsSourceDir(folder, source)) {
            run.changed = true
            return
        }
        val titles = folder.listOrNull(context)
        if (titles == null) {
            run.unreadable = true
            return
        }
        titles.filter { it.isDirectory && !it.name.isNullOrBlank() && !it.name!!.startsWith('.') }
            .forEach { title -> moveTitle(run, title, source) }
        folder.parkIfSpent(context)
    }

    private fun moveTitle(run: Run, title: UniFile, source: String) {
        val twin = provider.novelDir(source, title.name!!)
        if (twin == null) {
            logcat(LogPriority.WARN) { "Novel download ${title.name} stays: its folder under $source cannot be made" }
            return
        }
        if (twin.listOrNull(context) == null || title.listOrNull(context) == null) {
            run.unreadable = true
            return
        }
        val carry = DownloadFolderMerge.merge(context, from = title, into = twin)
        if (carry.changed) run.changed = true
        if (!carry.finished) logcat(LogPriority.WARN) { "Novel download ${title.name} was not all moved" }
    }

    /**
     * The names a folder of [source] can have: its id, the name it takes now, and the label preview builds gave it
     * (`Name (LANG)` for an app catalogue, `id (Name)` for a plugin) or recorded, under either non-ASCII setting.
     */
    private fun labelFolderNames(source: String, identity: LnSourceIdentity, recorded: String?): Set<String> {
        val name = identity.name.takeIf { it.isNotBlank() && it != source }
        val label = when {
            isNovelAppSourceId(source) && name != null ->
                identity.lang?.takeIf { it.isNotBlank() }?.let { "$name (${it.uppercase()})" } ?: name
            name != null -> "$source ($name)"
            else -> source
        }
        return listOfNotNull(source, label, recorded).flatMapTo(hashSetOf(provider.sourceDirName(source))) { raw ->
            listOf(false, true).map { DiskUtil.buildValidFilename(raw, disallowNonAscii = it) }
        }
    }

    private class Run {
        var changed = false

        // A listing the run needed failed, so the marks it began with stay owed
        var unreadable = false
    }
}
