package reikai.di

import eu.kanade.domain.source.interactor.ToggleIncognito
import eu.kanade.domain.track.store.DelayedTrackingStore
import eu.kanade.tachiyomi.data.cache.PagePreviewCache
import eu.kanade.tachiyomi.data.coil.MangaCoverMetadata
import eu.kanade.tachiyomi.data.saver.ImageSaver
import exh.GalleryAdder
import exh.eh.EHentaiUpdateHelper
import exh.eh.EHentaiUpdateWorker
import exh.favorites.EhFavoritesBackupWorker
import exh.md.MangaDexSyncWorker
import exh.pref.DelegateSourcePreferences
import exh.source.ExhPreferences
import exh.uconfig.EHConfigurator
import exh.ui.login.EhLoginActivity
import kotlinx.coroutines.CoroutineScope
import mihon.core.metro.AppCoroutineScope
import mihon.core.migration.migrations.ChapterNameFoldMigration
import mihon.core.migration.migrations.LocalSeriesLanguageMigration
import mihon.core.migration.migrations.MergedDuplicateCarryMigration
import reikai.data.backup.RestoreReportStore
import reikai.data.local.LocalFileJournalReplay
import reikai.data.notification.ChapterNotice
import reikai.data.novel.update.NovelUpdateWorker
import reikai.data.task.AppTaskProgress
import reikai.data.track.TrackerRefreshWorker
import reikai.domain.category.GetNovelCategories
import reikai.domain.chapter.ChapterCopyMarkRepository
import reikai.domain.chapter.ChapterReview
import reikai.domain.entry.ResetEntryViewerFlags
import reikai.domain.extension.ExtensionUpdateCounts
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.local.LocalChapterMoveRepository
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.MangaPreferences
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.interactor.RepairNovelDetails
import reikai.domain.novel.track.NovelDelayedTrackingStore
import reikai.domain.novel.track.NovelDelayedTrackingUpdateWorker
import reikai.domain.recommendation.ReikaiRecommendationPreferences
import reikai.domain.recommendation.taste.RefreshTrackerLibrary
import reikai.domain.recommendation.taste.TasteLibraryRepository
import reikai.domain.recommendation.taste.TrackerLibraryFetcher
import reikai.domain.source.ReikaiSourcePreferences
import reikai.domain.source.ResolveEntryLink
import reikai.domain.task.TaskBannerPreferences
import reikai.domain.translate.TranslationPreferences
import reikai.novel.download.NovelDownloadCache
import reikai.novel.download.NovelDownloadWorker
import reikai.novel.export.NovelEpubExportWorker
import reikai.novel.font.NovelFontManager
import reikai.novel.host.LnPluginHost
import reikai.novel.network.NovelImageRequests
import reikai.novel.source.NovelSourceManager
import reikai.novel.source.ireader.IReaderHostServices
import reikai.novel.update.LnPluginUpdateChecker
import reikai.novel.update.LnPluginUpdateNotifier
import reikai.presentation.details.DetailsPageTranslations
import reikai.presentation.details.MangaEntryCoverViewModel
import reikai.presentation.details.VolumePicking
import reikai.presentation.library.MangaLibraryAdapter
import reikai.presentation.library.NovelLibraryAdapter
import reikai.presentation.migrate.flow.MigrationAdapters
import reikai.presentation.novel.browse.NovelLibraryAdder
import reikai.presentation.novel.details.NovelCoverViewModel
import reikai.presentation.reader.ReadAloudSession
import reikai.presentation.recents.MangaRecentsAdapter
import reikai.presentation.recents.NovelRecentsAdapter
import reikai.presentation.widget.UnifiedUpdatesGlanceWidget
import reikai.presentation.widget.UnifiedUpdatesWidgetManager
import reikai.translate.FinishedChapters
import reikai.translate.PaidRequests
import reikai.translate.TranslationActions
import reikai.translate.TranslationLinks
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationQueue
import reikai.translate.engine.TranslationEngines
import reikai.translate.mlkit.MlKitTranslator
import reikai.translate.page.MangaPagesExportWorker
import reikai.translate.page.model.PageModels
import reikai.util.LauncherIconState
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.manga.interactor.GetExhFavoriteMangaWithMetadata
import tachiyomi.domain.manga.interactor.GetFlatMetadataById
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.InsertFlatMetadata
import tachiyomi.domain.storage.service.StorageManager

/**
 * Reikai's members of the app graph. `AppGraph` extends this, so each is still read as
 * `context.appGraph.x`; keeping them here leaves `AppGraph` close enough to Mihon's to sync by hunk.
 */
interface ReikaiGraph {
    val delayedTrackingStore: DelayedTrackingStore
    val novelDelayedTrackingStore: NovelDelayedTrackingStore

    fun inject(novelDownloadWorker: NovelDownloadWorker)
    fun inject(novelUpdateWorker: NovelUpdateWorker)
    fun inject(trackerRefreshWorker: TrackerRefreshWorker)
    fun inject(novelEpubExportWorker: NovelEpubExportWorker)

    fun inject(mangaPagesExportWorker: MangaPagesExportWorker)
    fun inject(eHentaiUpdateWorker: EHentaiUpdateWorker)
    fun inject(ehFavoritesBackupWorker: EhFavoritesBackupWorker)
    fun inject(mangaDexSyncWorker: MangaDexSyncWorker)
    fun inject(novelDelayedTrackingUpdateWorker: NovelDelayedTrackingUpdateWorker)

    // Mihon's own widgets inject through PresentationWidgetGraph, contributed from presentation-widget.
    fun inject(unifiedUpdatesGlanceWidget: UnifiedUpdatesGlanceWidget)

    fun inject(ehLoginActivity: EhLoginActivity)

    val preferenceStore: PreferenceStore

    // Advanced settings' clear rows forget the site storage plugins keep.
    val lnPluginHost: LnPluginHost

    /** Read aloud, which the reader host asks whether a following launch is its own. */
    val readAloudSession: ReadAloudSession
    val translationQueue: TranslationQueue

    /** The manga page models, which their download worker reaches. */
    val pageModels: PageModels

    // The translation settings screen's engine list, its test, what reads manga pages (which the page model
    // download reads too) and Clear translations
    val translationPreferences: TranslationPreferences
    val translationEngines: TranslationEngines
    val paidRequests: PaidRequests
    val chapterNotice: ChapterNotice
    val translationPlanning: TranslationPlanning
    val translationActions: TranslationActions
    val mlKitTranslator: MlKitTranslator

    /** The local move kernel, whose translation carries a start replays when a kill cut them off. */
    val chapterReview: ChapterReview
    val translationLinks: TranslationLinks
    val localChapterMoves: LocalChapterMoveRepository

    // Read through Context.appGraph by companions, objects and composable bodies, none of which can
    // be member-injected. migrationAdapters is read from the migrate screens, which pick one by
    // content type at runtime.
    val migrationAdapters: MigrationAdapters
    val exhPreferences: ExhPreferences
    val delegateSourcePreferences: DelegateSourcePreferences
    val ehConfigurator: EHConfigurator
    val eHentaiUpdateHelper: EHentaiUpdateHelper

    // Unscoped on purpose: the adder snapshots the enabled-language and disabled-source preferences
    // at construction, so every read has to build a fresh one.
    val galleryAdder: GalleryAdder
    val novelPreferences: NovelPreferences
    val novelLibraryAdder: NovelLibraryAdder // a tap on a listed novel stores its row to open it
    val mangaPreferences: MangaPreferences // the Downloads settings read the manga delays
    val resetEntryViewerFlags: ResetEntryViewerFlags
    val novelSourceManager: NovelSourceManager
    val iReaderHostServices: IReaderHostServices // the extension loader builds IReader sources with it
    val novelImageRequests: NovelImageRequests // novel covers and pictures take their source's headers
    val imageSaver: ImageSaver // the reader's picture viewer saves and shares from the host
    val extensionUpdateCounts: ExtensionUpdateCounts // the Browse badge counts plugin updates too
    val reikaiRecommendationPreferences: ReikaiRecommendationPreferences
    val lnPluginUpdateChecker: LnPluginUpdateChecker
    val lnPluginUpdateNotifier: LnPluginUpdateNotifier // the plugin update job posts and clears its notice
    val refreshTrackerLibrary: RefreshTrackerLibrary
    val reikaiLibraryPreferences: ReikaiLibraryPreferences
    val reikaiSourcePreferences: ReikaiSourcePreferences
    val taskBannerPreferences: TaskBannerPreferences // switches in the Library, Data, Browse and Translation settings

    /** The jobs the app-state banner shows; the translation job reports its own there. */
    val appTaskProgress: AppTaskProgress
    val restoreReportStore: RestoreReportStore // the Data settings' last-report row
    val chapterCopyMarks: ChapterCopyMarkRepository
    val reconcileMergedChapters: ReconcileMergedChapters
    val volumePicking: VolumePicking
    val finishedChapters: FinishedChapters // both details lists' translated marks
    val detailsPageTranslations: DetailsPageTranslations // both details pages' translated texts and names
    val launcherIconState: LauncherIconState // the app header and the icon picker read it

    val pagePreviewCache: PagePreviewCache
    val mangaCoverMetadata: MangaCoverMetadata
    val novelDownloadCache: NovelDownloadCache // Settings invalidates both download indexes
    val mangaMergeManager: MangaMergeManager
    val novelMergeManager: NovelMergeManager
    val novelFontManager: NovelFontManager
    val resolveEntryLink: ResolveEntryLink
    val storageManager: StorageManager // the storage picker checks a folder before saving it
    val unifiedUpdatesWidgetManager: UnifiedUpdatesWidgetManager // the receiver reports widgets placed

    // The two details adapters build their cover model for whichever entry the source chip is showing,
    // so the id arrives at call time and the factory is what the graph can hand over.
    val mangaCoverViewModelFactory: MangaEntryCoverViewModel.Factory
    val novelCoverViewModelFactory: NovelCoverViewModel.Factory

    // The library engine owns exactly one adapter pair, built from the tab's own three models, so the
    // models arrive at call time here too.
    val mangaLibraryAdapterFactory: MangaLibraryAdapter.Factory
    val novelLibraryAdapterFactory: NovelLibraryAdapter.Factory
    val mangaRecentsAdapterFactory: MangaRecentsAdapter.Factory
    val novelRecentsAdapterFactory: NovelRecentsAdapter.Factory
    val tasteLibraryRepository: TasteLibraryRepository
    val trackerLibraryFetchers: List<TrackerLibraryFetcher> // Settings draws each pull switch from its fetcher

    val categoryRepository: CategoryRepository // Settings counts every category of both libraries

    // Interactors are unscoped, so every read builds a fresh instance; they hold no state to share.
    val getNovelCategories: GetNovelCategories

    // MetroInjektRegistrar reads these three to answer source-api's MetadataSource Injekt reads.
    val getManga: GetManga
    val getFlatMetadataById: GetFlatMetadataById
    val insertFlatMetadata: InsertFlatMetadata

    val getExhFavoriteMangaWithMetadata: GetExhFavoriteMangaWithMetadata
    val toggleIncognito: ToggleIncognito
    val repairNovelDetails: RepairNovelDetails

    // A settings action whose writes must outlive the screen, and stay off the main thread, runs here
    @AppCoroutineScope
    val appCoroutineScope: CoroutineScope

    // App retries, at each launch, a download folder merge the upgrade's dedupe left unfinished
    val mergedDuplicateCarryMigration: MergedDuplicateCarryMigration

    // App finishes, at each launch, a chapter name fold backfill a kill cut off
    val chapterNameFoldMigration: ChapterNameFoldMigration
    val localSeriesLanguageMigration: LocalSeriesLanguageMigration

    // App repairs, at each launch, a local file rename or replace a kill cut off between its disk and row steps
    val localFileJournalReplay: LocalFileJournalReplay
}
