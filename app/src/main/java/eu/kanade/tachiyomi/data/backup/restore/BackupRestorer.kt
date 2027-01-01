package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.net.Uri
import dev.zacsweers.metro.Assisted
import dev.zacsweers.metro.AssistedFactory
import dev.zacsweers.metro.AssistedInject
import eu.kanade.tachiyomi.data.backup.BackupNotifier
import eu.kanade.tachiyomi.data.backup.BackupProtoReader
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupCustomMangaInfo
import eu.kanade.tachiyomi.data.backup.models.BackupCustomNovelInfo
import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.data.backup.models.BackupFeedRow
import eu.kanade.tachiyomi.data.backup.models.BackupFields
import eu.kanade.tachiyomi.data.backup.models.BackupLocalVolumeFields
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupMangaMergeGroup
import eu.kanade.tachiyomi.data.backup.models.BackupMangaSourceRef
import eu.kanade.tachiyomi.data.backup.models.BackupManualOrderFields // RK
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupNovelCategory
import eu.kanade.tachiyomi.data.backup.models.BackupNovelFont
import eu.kanade.tachiyomi.data.backup.models.BackupNovelMergeGroup
import eu.kanade.tachiyomi.data.backup.models.BackupNovelSource
import eu.kanade.tachiyomi.data.backup.models.BackupNovelSourceRef
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSavedSearch
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.LegacyCustomInfo
import eu.kanade.tachiyomi.data.backup.models.backedUpSourceName
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.FeedRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.util.system.createFileInCacheDir
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import reikai.data.backup.ApprovedRepos
import reikai.data.backup.ForeignMergeReader
import reikai.data.backup.ForeignMerges
import reikai.data.backup.IncomingHiddenMarks
import reikai.data.backup.RestoreCategoryOrder
import reikai.data.backup.RestoreExtensionInstaller
import reikai.data.backup.RestoreHiddenEntries
import reikai.data.backup.RestoreInstallSources
import reikai.data.backup.RestoreReportStore
import reikai.data.backup.RestoreSection
import reikai.data.backup.backedUpNovelSources
import reikai.data.backup.isForeignMergedRow
import reikai.data.backup.mangaScaleEvidence
import reikai.data.backup.novelTrackScores
import reikai.data.backup.rescaleKitsu
import reikai.data.backup.restoreBatch
import reikai.data.backup.restoredOwners
import reikai.data.backup.universalOrders
import reikai.data.local.CombineLocalVolumes
import reikai.domain.backup.BackupWriterFields
import reikai.domain.backup.KitsuBackupScoreScale
import reikai.domain.backup.RestoreReviewRows
import reikai.domain.db.Transactions
import reikai.domain.library.ContentType
import reikai.domain.library.LibraryManualOrderRepository
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.library.StoredType
import reikai.domain.library.contentType
import reikai.domain.local.VolumeOwner
import reikai.domain.manga.AdultContentChecker
import reikai.domain.merge.AlignGroupCategories
import reikai.domain.merge.GatherGroupViewerFlags
import reikai.domain.merge.MergeGroupReconstruction
import reikai.domain.merge.PrefEraGrouping
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.novel.model.withDisplayBitFromSort
import reikai.novel.download.NovelDownloadCache
import reikai.novel.font.NovelFontManager
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSourceManager
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.plusAssign

@OptIn(ExperimentalAtomicApi::class)
@AssistedInject
class BackupRestorer(
    @Assisted private val notifier: BackupNotifier,
    @Assisted private val isSync: Boolean,
    private val context: Context,
    private val downloadCache: DownloadCache,
    private val categoriesRestorer: CategoriesRestorer,
    private val preferenceRestorer: PreferenceRestorer,
    // RK: no ExtensionStoreRestorer, a backup store comes back only through RestoreExtensionInstaller.addTrusted
    private val mangaRestorer: MangaRestorer,
    private val parser: ProtoBuf, // RK: the streaming restore decodes field by field, no BackupDecoder
    private val sourceManager: SourceManager,
    private val stubSourceRepository: StubSourceRepository,
    // RK -->
    private val novelSourceManager: NovelSourceManager,
    private val novelRestorer: NovelRestorer,
    private val feedRestorer: FeedRestorer,
    private val reconcileMergedChapters: ReconcileMergedChapters,
    private val novelDownloadCache: NovelDownloadCache,
    private val adultContentChecker: AdultContentChecker,
    private val transactions: Transactions,
    private val reikaiLibraryPreferences: ReikaiLibraryPreferences,
    private val alignGroupCategories: AlignGroupCategories,
    private val gatherGroupViewerFlags: GatherGroupViewerFlags,
    private val restoreExtensionInstaller: RestoreExtensionInstaller,
    private val restoreInstallSources: RestoreInstallSources,
    private val manualOrder: LibraryManualOrderRepository,
    private val novelFonts: NovelFontManager,
    private val combineLocalVolumes: CombineLocalVolumes,
    private val restoreHiddenEntries: RestoreHiddenEntries,
    private val restoreCategoryOrder: RestoreCategoryOrder,
    private val restoreReport: RestoreReportStore,
    private val restoreReviewRows: RestoreReviewRows,
    // RK <--
) {

    @AssistedFactory
    fun interface Factory {
        fun create(notifier: BackupNotifier, isSync: Boolean): BackupRestorer
    }

    private var restoreAmount = 0
    private val restoreProgress = AtomicInt(0)
    // RK: errors is the report's failures, so the error log and the report list the same ones (RestoreReportStore)

    /**
     * Mapping of source ID to source name from backup data
     */
    private var sourceMapping: Map<Long, String> = emptyMap()

    suspend fun restore(uri: Uri, options: RestoreOptions, trusted: ApprovedRepos?) { // RK: trusted
        val startTime = System.currentTimeMillis()
        restoreReport.begin(restoreSections(options)) // RK: a rerun of the same work starts it afresh

        // RK: a restored merge group has no stored cross-source stitch yet, and until it does the group
        // badges the leading source's own unread count instead of the group's. Stitching here rather
        // than waiting for the next library update, because a fresh install marks every migration done
        // without running it, so nothing else fills it in. A restore that fails or is cancelled midway
        // has already written groups and chapters, so it is stitched too.
        reconcileMergedChapters.afterPass { restoreFromFile(uri, options, trusted) } // RK: trusted

        // Invalidate download cache to ensure UI reflects any restored downloads
        if (options.libraryEntries) {
            try {
                downloadCache.invalidateCache()
                novelDownloadCache.invalidate() // RK
            } catch (e: Exception) {
                logcat(LogPriority.ERROR, e) { "Failed to invalidate download cache after restore" }
            }
        }

        val time = System.currentTimeMillis() - startTime

        val logFile = writeErrorLog()

        notifier.showRestoreComplete(
            time,
            restoreReport.report.value?.failureCount ?: 0, // RK
            logFile.parent,
            logFile.name,
            isSync,
        )
    }

    // RK: restore streams the backup instead of decoding the whole file into memory (which OOMs on a
    // large library, the read side of unseensnick/Reikai#53). Pass 1 (readBackupSummary) gathers the small fields
    // and counts the library entries; the entries themselves are streamed and restored one bounded
    // batch at a time in restoreMangaStream / restoreNovelsStream.
    private suspend fun restoreFromFile(uri: Uri, options: RestoreOptions, trusted: ApprovedRepos?) { // RK
        val incoming = IncomingHiddenMarks() // RK
        val summary = readBackupSummary(uri, incoming.takeIf { options.appSettings }) // RK

        // Store source mapping for error messages
        sourceMapping = summary.backupSources.associate { it.sourceId to it.name }

        if (options.libraryEntries) {
            restoreSourceNames(summary.backupSources)
            // RK: whole records, so the App settings carry after it is not refused as a source already known
            novelSourceManager.rememberBackedUp(
                backedUpNovelSources(summary.novelSourceNames, summary.backupPreferences),
            )
            // RK: the backup's Manual places follow the device's own
            if (options.categories) manualOrder.yieldToRestore()
            restoreAmount += summary.mangaCount + summary.novelCount
        }
        if (options.categories) {
            restoreAmount += 1
        }
        if (options.appSettings) {
            restoreAmount += 1
        }
        // RK: the backup's extension stores restore through restoreExtensions, which reports no progress of its own
        if (options.sourceSettings) {
            restoreAmount += 1
        }

        coroutineScope {
            // RK: categories must finish restoring BEFORE manga + app-settings, both of which map to
            // live categories by name (a manga's category assignments in MangaRestorer.restore;
            // the default-category pref in PreferenceRestorer). Otherwise an entry restored before its
            // categories exist loses them and lands in Default. Upstream fixes the same race by handing
            // the categories job to those two restorers to await; we await it once here instead, because
            // the novel stream below needs the same wait and would have to be threaded separately.
            if (options.categories) {
                restoreCategories(
                    summary.backupCategories,
                    summary.backupNovelCategories,
                    summary.sortOverridesStored,
                    summary.fromReikai,
                    summary.backupPreferences.takeIf { options.appSettings },
                ).join()
            }
            // RK: held, so the fonts below restore after the reader setting that names them
            val appPreferences = if (options.appSettings) {
                restoreAppPreferences(
                    summary.backupPreferences,
                    summary.backupCategories.takeIf { options.categories },
                    summary.backupNovelCategories.takeIf { options.categories }, // RK
                    incoming, // RK
                )
            } else {
                null
            }
            if (options.sourceSettings) {
                restoreSourcePreferences(summary.backupSourcePreferences) // RK: from the pass-1 summary
            }
            // RK: the fonts the restored reader settings name, after them, since a font restored under a cleaned
            // name rewrites the setting. Launched, so the library streams below start without waiting on the fonts.
            if (appPreferences != null) {
                launch {
                    restoreIsolated(RestoreSection.READER_FONTS, "reader fonts") {
                        appPreferences.join()
                        restoreNovelFonts(uri)
                    }
                    restoreReport.done(RestoreSection.READER_FONTS)
                }
            }
            // RK: both types' libraries run the one sequence, see restoreLibraryStream; after the app settings, since an
            // older backup's series name a translation prompt only those settings may hold (TranslationBackup.restore)
            if (options.libraryEntries) {
                launch {
                    appPreferences?.join()
                    restoreLibraryStream(uri, mangaLibrary(summary, options, incoming), options.categories)
                }
            }
            // RK -->
            if (options.savedSearches) {
                // Launched for the same reason: the novel stream below need not wait on it.
                launch {
                    restoreIsolated(RestoreSection.SAVED_SEARCHES, "saved searches") {
                        feedRestorer(summary.backupSavedSearches, summary.backupFeedRows)
                    }
                    restoreReport.done(RestoreSection.SAVED_SEARCHES)
                }
            }
            if (options.libraryEntries) {
                launch {
                    appPreferences?.join()
                    restoreLibraryStream(uri, novelLibrary(summary, options, incoming), options.categories)
                }
            }
            // RK <--
            // RK: restoreExtensionStores moved to restoreExtensions below, which adds only the stores the user trusted

            // TODO: optionally trigger online library + tracker update
        }
        // Without the library option too: the library already here holds the unavailable chapters the marks are for
        if (incoming.deferred.isNotEmpty()) {
            restoreIsolated(RestoreSection.APP_SETTINGS, "hidden chapters") {
                preferenceRestorer.restoreChapterMarks(incoming)
            }
        }
        restoreExtensions(summary, options, trusted) // RK
    }

    // RK --> once the rest is back: the backup repos the user trusted, then the apps and plugins it lacks
    private suspend fun restoreExtensions(summary: BackupSummary, options: RestoreOptions, trusted: ApprovedRepos?) {
        if (options.extensionStores) {
            restoreIsolated(RestoreSection.EXTENSION_REPOS, "extension repos") {
                // Null where the list kept for this restore could not be read
                val failures = trusted?.let { restoreExtensionInstaller.addTrusted(it) }
                    ?: listOf("The repos you trusted could not be read, so none were added")
                failures.forEach {
                    restoreReport.fail(RestoreSection.EXTENSION_REPOS, it)
                }
            }
            restoreReport.done(RestoreSection.EXTENSION_REPOS)
        }
        if (!options.extensions) return
        notifier.showRestoreProgress(
            context.stringResource(MR.strings.ext_installing),
            restoreProgress.load(),
            restoreAmount,
            isSync,
        )
        restoreIsolated(RestoreSection.EXTENSIONS, "extensions") {
            val preferences = summary.backupPreferences
                .filter { it.key in restoreInstallSources.pluginPreferenceKeys }
                .associate { it.key to it.value }
            restoreExtensionInstaller.install(summary.backupExtensions, preferences).forEach {
                restoreReport.fail(
                    RestoreSection.EXTENSIONS,
                    "Extension not reinstalled (${it.reason.label}): ${it.name}",
                )
            }
        }
        restoreReport.done(RestoreSection.EXTENSIONS)
    }

    // The sections the chosen options run, in the order a reader of the report expects them.
    private fun restoreSections(options: RestoreOptions) = buildList {
        if (options.categories) add(RestoreSection.CATEGORIES)
        if (options.libraryEntries) {
            add(RestoreSection.MANGA)
            add(RestoreSection.NOVELS)
        }
        if (options.appSettings) {
            add(RestoreSection.APP_SETTINGS)
            add(RestoreSection.READER_FONTS)
        }
        if (options.sourceSettings) add(RestoreSection.SOURCE_SETTINGS)
        if (options.savedSearches) add(RestoreSection.SAVED_SEARCHES)
        if (options.extensionStores) add(RestoreSection.EXTENSION_REPOS)
        if (options.extensions) add(RestoreSection.EXTENSIONS)
    }
    // RK <--

    // RK: pass 1. Decode only the small fields (kilobytes) and count the streamed library entries, so
    // the restore never has to hold every manga / novel and their chapters in memory at once.
    private suspend fun readBackupSummary(uri: Uri, incoming: IncomingHiddenMarks?): BackupSummary { // RK
        val backupCategories = mutableListOf<BackupCategory>()
        val backupSources = mutableListOf<BackupSource>()
        val backupPreferences = mutableListOf<BackupPreference>()
        val backupSourcePreferences = mutableListOf<BackupSourcePreferences>()
        val backupExtensions = mutableListOf<BackupExtension>() // RK
        val backupMangaMerges = mutableListOf<BackupMangaMergeGroup>()
        val backupCustomMangaInfo = mutableListOf<BackupCustomMangaInfo>()
        val backupNovelCategories = mutableListOf<BackupNovelCategory>()
        val backupNovelMerges = mutableListOf<BackupNovelMergeGroup>()
        val backupCustomNovelInfo = mutableListOf<BackupCustomNovelInfo>()
        val backupSavedSearches = mutableListOf<BackupSavedSearch>()
        val backupFeedRows = mutableListOf<BackupFeedRow>()
        val novelSourceNames = mutableMapOf<String, String>()
        val backupMangaUnmerges = mutableListOf<BackupMangaMergeGroup>()
        val backupNovelUnmerges = mutableListOf<BackupNovelMergeGroup>()
        var mergeGroupsStored = false
        var sortOverridesStored = false
        var kitsuNativeScale = false
        var fromReikai = false
        val trackScores = mutableListOf<Pair<Long, Double>>()
        var writerFields = BackupWriterFields()
        val foreignMerges = ForeignMergeReader()
        var mangaCount = 0
        var novelCount = 0

        BackupProtoReader(context).read(uri) { fieldNumber, data ->
            if (fieldNumber in BackupFields.REIKAI_ONLY) fromReikai = true
            when (fieldNumber) {
                BackupFields.MANGA -> {
                    mangaCount++
                    incoming?.read(StoredType.MANGA, parser, data) // RK
                    val evidence = parser.mangaScaleEvidence(data)
                    trackScores += evidence.trackScores
                    writerFields += evidence.writer
                    foreignMerges.read(parser, data)
                }
                BackupFields.NOVELS -> {
                    novelCount++
                    incoming?.read(StoredType.NOVELS, parser, data) // RK
                    trackScores += parser.novelTrackScores(data)
                }
                BackupFields.CATEGORIES ->
                    backupCategories.add(parser.decodeFromByteArray(BackupCategory.serializer(), data))
                BackupFields.SOURCES -> backupSources.add(parser.decodeFromByteArray(BackupSource.serializer(), data))
                BackupFields.PREFERENCES ->
                    backupPreferences.add(parser.decodeFromByteArray(BackupPreference.serializer(), data))
                BackupFields.SOURCE_PREFERENCES -> backupSourcePreferences.add(
                    parser.decodeFromByteArray(BackupSourcePreferences.serializer(), data),
                )
                BackupFields.EXTENSIONS -> // RK
                    backupExtensions.add(parser.decodeFromByteArray(BackupExtension.serializer(), data))
                BackupFields.MANGA_MERGES ->
                    backupMangaMerges.add(parser.decodeFromByteArray(BackupMangaMergeGroup.serializer(), data))
                BackupFields.CUSTOM_MANGA_INFO ->
                    backupCustomMangaInfo.add(parser.decodeFromByteArray(BackupCustomMangaInfo.serializer(), data))
                BackupFields.NOVEL_CATEGORIES ->
                    backupNovelCategories.add(parser.decodeFromByteArray(BackupNovelCategory.serializer(), data))
                BackupFields.NOVEL_MERGES ->
                    backupNovelMerges.add(parser.decodeFromByteArray(BackupNovelMergeGroup.serializer(), data))
                BackupFields.CUSTOM_NOVEL_INFO ->
                    backupCustomNovelInfo.add(parser.decodeFromByteArray(BackupCustomNovelInfo.serializer(), data))
                BackupFields.SAVED_SEARCHES ->
                    backupSavedSearches.add(parser.decodeFromByteArray(BackupSavedSearch.serializer(), data))
                BackupFields.FEED_ROWS ->
                    backupFeedRows.add(parser.decodeFromByteArray(BackupFeedRow.serializer(), data))
                BackupFields.NOVEL_SOURCES -> parser.decodeFromByteArray(BackupNovelSource.serializer(), data).let {
                    novelSourceNames[it.sourceId] = it.name
                }
                BackupFields.MANGA_UNMERGES ->
                    backupMangaUnmerges.add(parser.decodeFromByteArray(BackupMangaMergeGroup.serializer(), data))
                BackupFields.NOVEL_UNMERGES ->
                    backupNovelUnmerges.add(parser.decodeFromByteArray(BackupNovelMergeGroup.serializer(), data))
                BackupFields.MERGE_GROUPS_STORED -> mergeGroupsStored = true
                BackupFields.SORT_OVERRIDES_STORED -> sortOverridesStored = true
                BackupFields.KITSU_NATIVE_SCALE -> kitsuNativeScale = true
            }
        }

        // 38.sqm moved Kitsu to the native scale before either of the other two markers was written.
        val kitsuScoreScale =
            KitsuBackupScoreScale.of(
                kitsuNativeScale || sortOverridesStored || mergeGroupsStored,
                trackScores,
                writerFields,
            )
        return BackupSummary(
            mangaCount = mangaCount,
            novelCount = novelCount,
            backupCategories = backupCategories,
            backupSources = backupSources,
            backupPreferences = backupPreferences,
            backupSourcePreferences = backupSourcePreferences,
            backupExtensions = backupExtensions, // RK
            backupMangaMerges = backupMangaMerges,
            legacyCustomInfo = LegacyCustomInfo(backupCustomMangaInfo, backupCustomNovelInfo),
            backupNovelCategories = backupNovelCategories,
            backupNovelMerges = backupNovelMerges,
            backupSavedSearches = backupSavedSearches,
            backupFeedRows = backupFeedRows,
            novelSourceNames = novelSourceNames,
            mergeGroupsStored = mergeGroupsStored,
            sortOverridesStored = sortOverridesStored,
            fromReikai = fromReikai,
            novelDisplayBitStored = sortOverridesStored || novelSourceNames.isNotEmpty(),
            kitsuScoreScale = kitsuScoreScale,
            backupMangaUnmerges = backupMangaUnmerges,
            backupNovelUnmerges = backupNovelUnmerges,
            foreignMerges = foreignMerges.merges(kitsuScoreScale),
        )
    }

    private data class BackupSummary(
        val mangaCount: Int,
        val novelCount: Int,
        val backupCategories: List<BackupCategory>,
        val backupSources: List<BackupSource>,
        val backupPreferences: List<BackupPreference>,
        val backupSourcePreferences: List<BackupSourcePreferences>,
        val backupExtensions: List<BackupExtension>, // RK
        val backupMangaMerges: List<BackupMangaMergeGroup>,
        // An older backup's root custom-info lists, folded onto each entry as it is decoded.
        val legacyCustomInfo: LegacyCustomInfo,
        val backupNovelCategories: List<BackupNovelCategory>,
        val backupNovelMerges: List<BackupNovelMergeGroup>,
        val backupSavedSearches: List<BackupSavedSearch>,
        val backupFeedRows: List<BackupFeedRow>,
        // Absent from a backup made before novels recorded their source names.
        val novelSourceNames: Map<String, String>,
        // False for a 0.3.x backup, whose same-title groups were never stored; the unmerges are its own.
        val mergeGroupsStored: Boolean,
        // False for a backup written before the sort-override bit, whose flags alone hold each category's sort.
        val sortOverridesStored: Boolean,
        // Carries a field only Reikai writes, so a low flag bit on its categories is the override bit, not
        // the per-category display mode Mihon retired without clearing.
        val fromReikai: Boolean,
        // False for a backup written before a novel's title display had its own local bit (46.sqm). The
        // sort-override marker and the novel source names both postdate that bit, so either one proves it.
        val novelDisplayBitStored: Boolean,
        // Decided over both types' tracks before either stream restores one.
        val kitsuScoreScale: KitsuBackupScoreScale,
        val backupMangaUnmerges: List<BackupMangaMergeGroup>,
        val backupNovelUnmerges: List<BackupNovelMergeGroup>,
        // Another app's merged entries, applied to their members as the stream decodes them.
        val foreignMerges: ForeignMerges,
    ) {
        /**
         * The pref-era grouping inputs for [contentType], or null when this backup stores every group.
         * A switch the backup does not carry (no app settings in it) reads as its 0.3.x default.
         */
        fun <R> prefEra(
            contentType: ContentType,
            prefs: ReikaiLibraryPreferences,
            favorites: List<PrefEraGrouping.Favorite<R>>,
            unmerges: List<List<R>>,
        ): PrefEraGrouping<R>? {
            if (mergeGroupsStored) return null
            val switches = MergeGroupReconstruction.titleSwitches(contentType, prefs) { pref ->
                (backupPreferences.find { it.key == pref.key() }?.value as? BooleanPreferenceValue)?.value
                    ?: pref.defaultValue()
            }
            return PrefEraGrouping(favorites, unmerges, switches)
        }
    }

    // RK: the light-novel library's half of restoreLibraryStream. Its categories restored with the manga ones, up front.
    private fun novelLibrary(
        summary: BackupSummary,
        options: RestoreOptions,
        incoming: IncomingHiddenMarks,
    ): LibraryRestore<BackupNovel, String, BackupNovelSourceRef> {
        // With Categories off, novels are not assigned to same-named pre-existing categories either, as manga's
        // are not. Pinned by RestoreCategoryGateConformanceTest.
        val membershipCategories = if (options.categories) summary.backupNovelCategories else emptyList()
        val universalOrders = summary.backupCategories.universalOrders()
        return LibraryRestore(
            type = StoredType.NOVELS,
            fieldNumber = BackupFields.NOVELS,
            kind = "Novel",
            nouns = "novel" to "novels",
            mergeGroupsStored = summary.mergeGroupsStored,
            decode = {
                summary.legacyCustomInfo.decodeNovel(parser, it).rescaleKitsu(summary.kitsuScoreScale).apply {
                    if (!summary.novelDisplayBitStored) chapterFlags = withDisplayBitFromSort(chapterFlags)
                }
            },
            ref = { it.source to it.url },
            isLocal = { LocalNovelSource.isLocal(it.source) },
            libraryHidden = { it.libraryHidden },
            favorite = { novel ->
                PrefEraGrouping.Favorite(BackupNovelSourceRef(novel.url, novel.source), novel.title, novel.author)
                    .takeIf { novel.favorite }
            },
            restore = {
                novelRestorer.restore(
                    it,
                    membershipCategories,
                    options.keepLibraryCategories,
                    universalOrders,
                    restoreReport::chapterConflicts,
                    { source, links -> incoming.placed(StoredType.NOVELS, source, links) },
                )
            },
            title = { it.title },
            sourceName = { summary.novelSourceNames.backedUpSourceName(it.source) },
            isAdult = { adultContentChecker.adultNovelIdsAmong(listOf(it.toNovelImpl())).isNotEmpty() },
            unclaimedCustomInfo = {
                summary.legacyCustomInfo.unclaimedNovels().forEach { (ref, info) ->
                    novelRestorer.restoreCustomInfo(ref.first, ref.second, info)
                }
            },
            merges = { favorites ->
                novelRestorer.restoreMerges(
                    summary.backupNovelMerges,
                    summary.prefEra(
                        ContentType.NOVELS,
                        reikaiLibraryPreferences,
                        favorites,
                        summary.backupNovelUnmerges.map { it.refs },
                    ),
                )
            },
            restoredId = { (source, url) -> novelRestorer.restoredId(source, url) },
            keptPlacements = { if (options.keepLibraryCategories) novelRestorer.libraryIds() else emptySet() },
        )
    }

    // Without a stub, a source that isn't installed has no name for the next backup to write
    private suspend fun restoreSourceNames(backupSources: List<BackupSource>) {
        backupSources
            .filter { it.name.isNotBlank() }
            .filter {
                sourceManager.get(it.sourceId) == null && stubSourceRepository.getStubSource(it.sourceId) == null
            }
            .forEach { stubSourceRepository.upsertStubSource(it.sourceId, lang = "", name = it.name) }
    }

    // RK: takes the novel categories and the sort settings too
    private fun CoroutineScope.restoreCategories(
        backupCategories: List<BackupCategory>,
        // RK -->
        // before the app settings, so both content types' category-id settings translate inline
        backupNovelCategories: List<BackupNovelCategory>,
        sortOverridesStored: Boolean,
        fromReikai: Boolean,
        restoredPreferences: List<BackupPreference>?,
        // RK <--
    ) = launch {
        ensureActive()
        // RK --> one transaction, so a stop between creating the categories and ordering them creates none, and a
        // rerun does not read the rows it made as the device's own, which keep their places
        transactions.run {
            val existingCategories = restoreCategoryOrder.existing()
            categoriesRestorer(backupCategories, sortOverridesStored, restoredPreferences, fromReikai)
            novelRestorer.restoreCategories(backupNovelCategories, sortOverridesStored)
            restoreCategoryOrder.restore(existingCategories, backupCategories, backupNovelCategories)
        }
        if (backupCategories.isNotEmpty() || backupNovelCategories.isNotEmpty()) {
            categoriesRestorer.restoreCategorizedDisplay()
        }
        restoreReport.done(RestoreSection.CATEGORIES)
        // RK <--

        val progress = restoreProgress.incrementAndFetch()
        notifier.showRestoreProgress(
            context.stringResource(MR.strings.categories),
            progress,
            restoreAmount,
            isSync,
        )
    }

    // RK: the manga library's half of restoreLibraryStream: field 1 restored in bounded batches inside a DB
    // transaction (each restore also opens its own, harmlessly nested), in file order, as upstream's now are too.
    private fun mangaLibrary(
        summary: BackupSummary,
        options: RestoreOptions,
        incoming: IncomingHiddenMarks, // RK
    ): LibraryRestore<BackupManga, Long, BackupMangaSourceRef> {
        val backupCategories = if (options.categories) summary.backupCategories else emptyList()
        return LibraryRestore(
            type = StoredType.MANGA,
            fieldNumber = BackupFields.MANGA,
            kind = "Manga",
            nouns = "manga" to "manga",
            mergeGroupsStored = summary.mergeGroupsStored,
            decode = {
                summary.legacyCustomInfo.decodeManga(parser, it).rescaleKitsu(summary.kitsuScoreScale)
                    .let(summary.foreignMerges::applyTo)
            },
            ref = { it.source to it.url },
            isLocal = { it.source == LocalSource.ID },
            libraryHidden = { it.libraryHidden },
            favorite = { manga ->
                PrefEraGrouping.Favorite(BackupMangaSourceRef(manga.url, manga.source), manga.title, manga.author)
                    .takeIf { manga.favorite && !manga.isForeignMergedRow }
            },
            restore = {
                if (!it.isForeignMergedRow) {
                    mangaRestorer.restore(
                        listOf(it),
                        backupCategories,
                        options.keepLibraryCategories,
                        restoreReport::chapterConflicts,
                        { source, links -> incoming.placed(StoredType.MANGA, source.toString(), links) },
                    )
                }
            },
            title = { it.title },
            sourceName = { sourceMapping.backedUpSourceName(it.source) },
            isAdult = { adultContentChecker.adultIdsAmong(listOf(it.getMangaImpl())).isNotEmpty() },
            unclaimedCustomInfo = {
                summary.legacyCustomInfo.unclaimedManga().forEach { (ref, info) ->
                    mangaRestorer.restoreCustomInfo(ref.first, ref.second, info)
                }
            },
            merges = { favorites ->
                mangaRestorer.restoreMerges(
                    summary.backupMangaMerges,
                    summary.prefEra(
                        ContentType.MANGA,
                        reikaiLibraryPreferences,
                        favorites,
                        summary.backupMangaUnmerges.map { it.refs },
                    ),
                    summary.foreignMerges.groups,
                )
            },
            restoredId = { (source, url) -> mangaRestorer.restoredId(source, url) },
            keptPlacements = { if (options.keepLibraryCategories) mangaRestorer.libraryIds() else emptySet() },
        )
    }

    // RK: what one content type's library restore spells its own way. The steps and their order are
    // restoreLibraryStream's alone, so a step added there reaches both types.
    private class LibraryRestore<B : BackupLocalVolumeFields, S, R>(
        val type: StoredType,
        val fieldNumber: Int,
        val kind: String,
        /** The type's singular and plural in the error log. */
        val nouns: Pair<String, String>,
        /** Whether the backup carries its merge groups; an older one has them rebuilt from its favorites. */
        val mergeGroupsStored: Boolean,
        val decode: (ByteArray) -> B,
        /** The source and url a restored entry is found by again. */
        val ref: (B) -> Pair<S, String>,
        val isLocal: (B) -> Boolean,
        val libraryHidden: (B) -> Boolean,
        /** The entry as an older backup's grouping reads it, or null when that grouping leaves it out. */
        val favorite: (B) -> PrefEraGrouping.Favorite<R>?,
        val restore: suspend (B) -> Unit,
        val title: (B) -> String,
        val sourceName: (B) -> String,
        val isAdult: suspend (B) -> Boolean,
        val unclaimedCustomInfo: suspend () -> Unit,
        val merges: suspend (favorites: List<PrefEraGrouping.Favorite<R>>) -> Unit,
        val restoredId: suspend (Pair<S, String>) -> Long?,
        /** The series whose own categories this restore keeps, read before any entry restores. */
        val keptPlacements: suspend () -> Set<Long>,
    )

    // RK: one content type's library: its entries streamed, then, once every entry has a fresh id, the steps
    // that read across entries. The order is load-bearing: local volumes regroup chapters across series, merges
    // need every member back, and hidden is applied after the merges (see RestoreHiddenEntries).
    private suspend fun <B, S, R> restoreLibraryStream(
        uri: Uri,
        library: LibraryRestore<B, S, R>,
        withCategories: Boolean,
    ) where B : BackupLocalVolumeFields, B : BackupManualOrderFields {
        val (noun, nouns) = library.nouns
        val section = when (library.type) {
            StoredType.MANGA -> RestoreSection.MANGA
            StoredType.NOVELS -> RestoreSection.NOVELS
        }
        val favorites = mutableListOf<PrefEraGrouping.Favorite<R>>()
        val owners = mutableListOf<VolumeOwner>()
        val localSeries = mutableListOf<String>()
        val hiddenRefs = mutableListOf<Pair<S, String>>()
        // Before a re-add clears one.
        val deviceHidden = restoreHiddenEntries.deviceHidden(library.type)
        val kept = library.keptPlacements()
        // The rows this type's entries insert lie above it, which the report's duplicate review reads.
        val idsBefore = restoreReviewRows.maxId(library.type)
        restoreEntryStream(
            uri,
            section = section,
            fieldNumber = library.fieldNumber,
            kind = library.kind,
            decode = {
                // A place in Default names no category of the backup, so without them it would still be written
                library.decode(it).also { entry -> if (!withCategories) entry.manualOrder = emptyList() }
            },
            restored = { entries ->
                entries.forEach { entry ->
                    val ref = library.ref(entry)
                    // Only a local series owns volumes; a real backup writes owner rows for no other.
                    if (library.isLocal(entry)) {
                        owners += entry.restoredOwners(ref.second)
                        localSeries += ref.second
                    }
                    if (library.libraryHidden(entry)) hiddenRefs += ref
                    if (!library.mergeGroupsStored) library.favorite(entry)?.let(favorites::add)
                }
            },
            restore = library.restore,
            title = library.title,
            sourceName = library.sourceName,
            isAdult = library.isAdult,
            // A favourite re-added mid-stream clears its whole group's hide (library_hidden.sq), so the device's
            // own go back after every batch: a restore stopped before its last step leaves none of them lost.
            afterBatch = {
                if (deviceHidden.isNotEmpty()) restoreHiddenEntries.keep(library.type, deviceHidden)
            },
        )
        restoreReport.added(section, idsBefore, restoreReviewRows.maxId(library.type))
        // Each step isolated: a failure is recorded and must not cancel the other type's stream mid-batch.
        restoreIsolated(section, "$noun custom info") { library.unclaimedCustomInfo() }
        restoreIsolated(section, "local $noun volumes") {
            combineLocalVolumes.restoreOwners(library.type, owners, localSeries)
        }
        currentCoroutineContext().ensureActive()
        restoreIsolated(section, "$noun merges") {
            library.merges(favorites)
            // Entries were filed one at a time from the backup, so a group can come back disagreeing.
            alignGroupCategories.align(library.type.contentType, kept)
            // A backup made before the upgrade that gathered them carries each member's own reader flags.
            gatherGroupViewerFlags.gather(library.type.contentType)
        }
        restoreIsolated(section, "hidden $nouns") {
            restoreHiddenEntries.restore(library.type, deviceHidden, hiddenRefs) { library.restoredId(it) }
        }
        restoreReport.done(section)
    }

    // RK: the streamed restore loop both content types run: [fieldNumber]'s entries are decoded one at a
    // time and restored in bounded batches through restoreBatch, which keeps a bad entry to itself.
    private suspend fun <B> restoreEntryStream(
        uri: Uri,
        section: RestoreSection,
        fieldNumber: Int,
        kind: String,
        decode: (ByteArray) -> B,
        // Each batch's entries that were stored, so a series that failed claims nothing in the steps after
        restored: (List<B>) -> Unit,
        restore: suspend (B) -> Unit,
        title: (B) -> String,
        sourceName: (B) -> String,
        isAdult: suspend (B) -> Boolean,
        afterBatch: suspend () -> Unit,
    ) {
        val batch = ArrayList<B>(RESTORE_CHUNK)
        suspend fun flush() {
            if (batch.isEmpty()) return
            // Part of the batch may have committed, entry by entry too, so its repair runs even when stopped.
            val failed = try {
                restoreBatch(batch, transactions, restore)
            } finally {
                withContext(NonCancellable) { afterBatch() }
            }
            failed.forEach { (entry, e) ->
                restoreReport.fail(section, "${title(entry)} [${sourceName(entry)}]: ${e.message}")
            }
            restored(batch.filter { entry -> failed.none { it.first === entry } })
            restoreReport.restored(section, batch.size - failed.size)
            restoreReport.save()
            restoreProgress += batch.size

            val last = batch.last()
            notifier.showRestoreProgress(
                title(last),
                restoreProgress.load(),
                restoreAmount,
                isSync,
                isAdult = isAdult(last),
            )
            batch.clear()
        }

        var read = 0
        // The other type's entries and the fonts are skipped unbuffered, since the three streams run at once.
        BackupProtoReader(context).read(uri, wants = { it == fieldNumber }) { _, data ->
            currentCoroutineContext().ensureActive()
            read++
            // The summary pass reads only a few fields of each entry, so one unreadable elsewhere shows up here,
            // and is skipped as a failed restore of it is.
            val entry = try {
                decode(data)
                // Any failure, not only the serializer's: decoding runs no suspension, so nothing here is a cancel.
            } catch (e: Exception) {
                restoreReport.fail(section, "$kind entry $read could not be read: ${e.message}")
                restoreProgress += 1
                return@read
            }
            batch.add(entry)
            if (batch.size >= RESTORE_CHUNK) flush()
        }
        flush()
    }

    // RK: a font runs to megabytes, so each is read from the file and restored on its own, never all held at once.
    // An unreadable one is skipped as an unreadable entry is, so the fonts after it still restore.
    private suspend fun restoreNovelFonts(uri: Uri) {
        var read = 0
        BackupProtoReader(context).read(uri, wants = { it == BackupFields.NOVEL_FONTS }) { _, data ->
            read++
            val font = try {
                parser.decodeFromByteArray(BackupNovelFont.serializer(), data)
            } catch (e: Exception) {
                restoreReport.fail(RestoreSection.READER_FONTS, "Font $read could not be read: ${e.message}")
                return@read
            }
            if (!novelFonts.restore(font.fileName, font.bytes)) {
                restoreReport.fail(RestoreSection.READER_FONTS, "Font not restored: ${font.fileName}")
            }
        }
    }

    // RK: run a post-loop restore phase, recording a failure instead of taking the whole restore down.
    private suspend fun restoreIsolated(section: RestoreSection, phase: String, block: suspend () -> Unit) {
        runCatchingCancellable { block() }.onFailure { restoreReport.fail(section, "$phase: ${it.message}") }
    }

    @IgnorableReturnValue
    private fun CoroutineScope.restoreAppPreferences(
        preferences: List<BackupPreference>,
        categories: List<BackupCategory>?,
        novelCategories: List<BackupNovelCategory>?, // RK
        incoming: IncomingHiddenMarks, // RK
    ) = launch {
        ensureActive()
        preferenceRestorer.restoreApp(
            preferences,
            categories,
            novelCategories, // RK
            incoming, // RK
        ).forEach { restoreReport.fail(RestoreSection.APP_SETTINGS, "Setting not restored: $it") } // RK
        restoreReport.done(RestoreSection.APP_SETTINGS) // RK

        val progress = restoreProgress.incrementAndFetch()
        notifier.showRestoreProgress(
            context.stringResource(MR.strings.app_settings),
            progress,
            restoreAmount,
            isSync,
        )
    }

    // RK: restoreExtensionStores is replaced by restoreExtensions, see the constructor's note
    @IgnorableReturnValue
    private fun CoroutineScope.restoreSourcePreferences(preferences: List<BackupSourcePreferences>) = launch {
        ensureActive()
        preferenceRestorer.restoreSource(preferences)
            .forEach { restoreReport.fail(RestoreSection.SOURCE_SETTINGS, "Source setting not restored: $it") } // RK
        restoreReport.done(RestoreSection.SOURCE_SETTINGS) // RK

        val progress = restoreProgress.incrementAndFetch()
        notifier.showRestoreProgress(
            context.stringResource(MR.strings.source_settings),
            progress,
            restoreAmount,
            isSync,
        )
    }

    private fun writeErrorLog(): File {
        try {
            val report = restoreReport.report.value // RK
            if (report != null && report.failureCount > 0) { // RK
                val file = context.createFileInCacheDir("reikai_restore_error.txt") // RK: Reikai-branded dump name
                val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())

                file.bufferedWriter().use { out ->
                    // RK --> the report's failures, of which it keeps the first MAX_LISTED_FAILURES
                    report.failures.forEach { failure ->
                        out.write("[${sdf.format(Date(failure.at))}] ${failure.message}\n")
                    }
                    val unlisted = report.failureCount - report.failures.size
                    if (unlisted > 0) out.write("... and $unlisted more\n")
                    // RK <--
                }
                return file
            }
        } catch (_: Exception) {
            // Empty
        }
        return File("")
    }

    // RK -->
    companion object {
        // RK: entries per DB transaction while streaming; also the memory bound (only this many
        // entries + their chapters are resident at once).
        private const val RESTORE_CHUNK = 100
    }
    // RK <--
}
