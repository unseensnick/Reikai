package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import dev.zacsweers.metro.Inject
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupCustomMangaInfo
import eu.kanade.tachiyomi.data.backup.models.BackupCustomNovelInfo
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupFeedRow
import eu.kanade.tachiyomi.data.backup.models.BackupFields
import eu.kanade.tachiyomi.data.backup.models.BackupMangaMergeGroup
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import eu.kanade.tachiyomi.data.backup.models.BackupNovelMergeGroup
import eu.kanade.tachiyomi.data.backup.models.BackupNovelSource
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSavedSearch
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.PreferenceValue
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.protobuf.ProtoBuf
import reikai.data.backup.FOREIGN_MERGED_SOURCE_ID
import reikai.data.backup.ForeignMergeReader
import reikai.data.backup.RestoreInstallPlan
import reikai.data.backup.RestoreInstallSources
import reikai.data.backup.scannedManga
import reikai.data.backup.scannedNovel
import reikai.novel.source.NovelSourceManager
import tachiyomi.domain.source.service.SourceManager

@Inject
class BackupFileValidator(
    // RK: kept, unlike upstream: the streaming reader needs it where upstream decodes the whole file.
    private val context: Context,
    private val sourceManager: SourceManager,
    private val trackerManager: TrackerManager,
    // RK: novels validate against their own source registry + the shared tracker manager.
    private val novelSourceManager: NovelSourceManager,
    private val parser: ProtoBuf,
    private val restoreInstalls: RestoreInstallSources, // RK: what the backup lacks here, and where it is listed
) {

    /**
     * Checks for critical backup file data.
     *
     * RK: streams the backup field by field (via [BackupProtoReader]) and decodes only the fields
     * [scan] names, the extension and plugin records included, instead of re-inflating the whole file, which OOMs on a
     * large backup (unseensnick/Reikai#53).
     *
     * @return List of missing sources or missing trackers. RK: and the extensions to install.
     */
    suspend fun validate(uri: Uri): Results {
        // RK --> the novel registry is empty until something loads the plugins, and a cold open straight to
        // restore is one, so without this every installed novel source reports as missing. Loading
        // starts every plugin, so a backup with no novels skips it.
        val scanned = scan(uri)
        val (backupSources, trackerIds, novelSources, novelSourceNames) = scanned
        if (novelSources.isNotEmpty()) novelSourceManager.ensureLoaded()
        // RK <--

        val sources = backupSources.associate { it.sourceId to it.name } // RK: streamed
        val missingSources = sources
            // RK: a TachiyomiSY or Komikku merged series' source, which no install provides and the restore leaves out
            .filterKeys { it != FOREIGN_MERGED_SOURCE_ID && sourceManager.get(it) == null }
            .map { (id, name) ->
                // Some backups store the id as the name, and sources without a stub were backed up with no name
                if (name.isBlank() || name.toLongOrNull() != null) {
                    sourceManager.getOrStub(id).toString()
                } else {
                    name
                }
            }
            .distinct()
            .sorted()

        val missingTrackers = trackerIds // RK: streamed, manga and novel ids in one set
            .mapNotNull { trackerManager.get(it) }
            .filter { !it.isLoggedIn }
            .map { it.name }
            .sorted()

        // RK --> fold in novel sources the restore can't satisfy, so the pre-restore warning covers
        // novels too. Named as manga's are: the backup's name, else this device's record, else the id.
        val missingNovelSources = novelSources
            .filter { novelSourceManager.get(it) == null }
            .map { id -> novelSourceNames[id]?.takeIf { it.isNotBlank() && it != id } ?: novelSourceManager.nameOf(id) }

        return Results(
            (missingSources + missingNovelSources).distinct().sorted(),
            missingTrackers,
            restoreInstalls.plan(
                restoreInstalls.missing(scanned.backupExtensions, scanned.pluginPreferences),
                scanned.backupExtensionStores,
                scanned.pluginPreferences,
            ),
        )
        // RK <--
    }

    // RK -->

    /**
     * Throws [IllegalStateException] when the file at [uri] does not decode, and resolves nothing: the
     * check a freshly written backup needs. Resolving novel sources loads every installed plugin and can
     * fetch over the network, which [validate] does only because the restore screen shows its answer.
     */
    suspend fun checkReadable(uri: Uri) {
        val _ = scan(uri)
    }

    // Streams the backup field by field and decodes only what validation reads.
    private suspend fun scan(uri: Uri): Scanned {
        val scanned = Scanned()
        val pluginKeys = restoreInstalls.pluginPreferenceKeys
        try {
            BackupProtoReader(context).read(uri) { fieldNumber, data ->
                when (fieldNumber) {
                    BackupFields.MANGA -> {
                        scanned.trackerIds.addAll(parser.scannedManga(data).trackerIds)
                        // Pass 1 reads a fork's merged entry as this does; nothing is kept, only a bad one refused.
                        ForeignMergeReader().read(parser, data)
                    }
                    BackupFields.SOURCES ->
                        scanned.backupSources.add(parser.decodeFromByteArray(BackupSource.serializer(), data))
                    BackupFields.NOVELS -> parser.scannedNovel(data).let {
                        scanned.novelSources.add(it.source)
                        scanned.trackerIds.addAll(it.trackerIds)
                    }
                    BackupFields.NOVEL_SOURCES -> parser.decodeFromByteArray(BackupNovelSource.serializer(), data).let {
                        scanned.novelSourceNames[it.sourceId] = it.name
                    }
                    BackupFields.EXTENSION_STORES -> scanned.backupExtensionStores.add(
                        parser.decodeFromByteArray(BackupExtensionStore.serializer(), data),
                    )
                    BackupFields.EXTENSIONS ->
                        scanned.backupExtensions.add(parser.decodeFromByteArray(BackupExtension.serializer(), data))
                    BackupFields.PREFERENCES ->
                        parser.decodeFromByteArray(BackupPreference.serializer(), data).let { (key, value) ->
                            if (key in pluginKeys) scanned.pluginPreferences[key] = value
                        }
                    // The rest of what a restore's first pass decodes, read only to refuse a malformed one here
                    // rather than after the user taps Restore.
                    else -> PASS_ONE_FIELDS[fieldNumber]?.let { val _ = parser.decodeFromByteArray(it, data) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw IllegalStateException(e)
        }
        return scanned
    }

    private data class Scanned(
        val backupSources: MutableList<BackupSource> = mutableListOf(),
        // Both content types share one tracker registry, so one id set covers both.
        val trackerIds: MutableSet<Long> = mutableSetOf(),
        val novelSources: MutableSet<String> = mutableSetOf(),
        // Field 717, absent from a backup made before it existed.
        val novelSourceNames: MutableMap<String, String> = mutableMapOf(),
        val backupExtensions: MutableList<BackupExtension> = mutableListOf(),
        val backupExtensionStores: MutableList<BackupExtensionStore> = mutableListOf(),
        // The App settings entries that record the installed plugins and plugin repos, by key.
        val pluginPreferences: MutableMap<String, PreferenceValue> = mutableMapOf(),
    )

    private companion object {
        /** The root fields BackupRestorer.readBackupSummary decodes that [scan] reads for nothing else. */
        val PASS_ONE_FIELDS: Map<Int, DeserializationStrategy<*>> = mapOf(
            BackupFields.CATEGORIES to BackupCategory.serializer(),
            BackupFields.SOURCE_PREFERENCES to BackupSourcePreferences.serializer(),
            BackupFields.MANGA_MERGES to BackupMangaMergeGroup.serializer(),
            BackupFields.MANGA_UNMERGES to BackupMangaMergeGroup.serializer(),
            BackupFields.CUSTOM_MANGA_INFO to BackupCustomMangaInfo.serializer(),
            BackupFields.NOVEL_CATEGORIES to BackupNovelCategory.serializer(),
            BackupFields.NOVEL_MERGES to BackupNovelMergeGroup.serializer(),
            BackupFields.NOVEL_UNMERGES to BackupNovelMergeGroup.serializer(),
            BackupFields.CUSTOM_NOVEL_INFO to BackupCustomNovelInfo.serializer(),
            BackupFields.SAVED_SEARCHES to BackupSavedSearch.serializer(),
            BackupFields.FEED_ROWS to BackupFeedRow.serializer(),
        )
    }
    // RK <--

    data class Results(
        val missingSources: List<String>,
        val missingTrackers: List<String>,
        val installs: RestoreInstallPlan, // RK: the backup's extension apps and plugins this device lacks
    )
}
