package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.restore.BackupRestorer
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.protobuf.ProtoBuf
import reikai.data.backup.ApprovedRepos
import reikai.data.backup.RestoreCategoryOrder
import reikai.data.backup.RestoreExtensionInstaller
import reikai.data.backup.RestoreHiddenEntries
import reikai.data.backup.RestoreReportStore
import reikai.data.local.CombineLocalVolumes
import reikai.domain.backup.RestoreReviewRows
import reikai.domain.db.PassThroughTransactions
import reikai.domain.db.Transactions
import reikai.domain.library.FakeLibraryManualOrderRepository
import reikai.domain.library.LibraryManualOrderRepository
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.merge.AlignGroupCategories
import reikai.domain.merge.GatherGroupViewerFlags
import reikai.domain.merge.ReconcileMergedChapters
import reikai.domain.novel.NovelPreferences
import reikai.novel.font.NovelFontManager
import reikai.novel.source.NovelSourceManager
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import java.io.File
import kotlin.io.path.createTempDirectory

/** Runs the real [BackupRestorer] over [backup] encoded as a file, every collaborator relaxed but those passed. */
suspend fun restoreEncoded(
    backup: Backup,
    options: RestoreOptions,
    categoriesRestorer: CategoriesRestorer = mockk(relaxed = true),
    mangaRestorer: MangaRestorer = mockk(relaxed = true),
    novelRestorer: NovelRestorer = mockk(relaxed = true),
    sourceManager: SourceManager = mockk(relaxed = true),
    stubSourceRepository: StubSourceRepository = mockk(relaxed = true),
    novelSourceManager: NovelSourceManager = mockk(relaxed = true),
    alignGroupCategories: AlignGroupCategories = mockk(relaxed = true),
    gatherGroupViewerFlags: GatherGroupViewerFlags = mockk(relaxed = true),
    manualOrder: LibraryManualOrderRepository = FakeLibraryManualOrderRepository(),
    restoreExtensionInstaller: RestoreExtensionInstaller = mockk(relaxed = true),
    trusted: ApprovedRepos = ApprovedRepos(),
    combineLocalVolumes: CombineLocalVolumes = mockk(relaxed = true),
    novelFonts: NovelFontManager = mockk(relaxed = true),
    preferenceRestorer: PreferenceRestorer = mockk(relaxed = true),
    restoreHiddenEntries: RestoreHiddenEntries = mockk(relaxed = true),
    restoreCategoryOrder: RestoreCategoryOrder = mockk(relaxed = true),
    transactions: Transactions = PassThroughTransactions,
    novelPreferences: NovelPreferences = NovelPreferences(InMemoryPreferenceStore()),
) = restoreFile(
    ProtoBuf.encodeToByteArray(Backup.serializer(), backup), options, categoriesRestorer, mangaRestorer,
    novelRestorer, sourceManager, stubSourceRepository, novelSourceManager, alignGroupCategories, manualOrder,
    restoreExtensionInstaller, trusted, combineLocalVolumes, novelFonts, preferenceRestorer, gatherGroupViewerFlags,
    restoreHiddenEntries = restoreHiddenEntries,
    restoreCategoryOrder = restoreCategoryOrder,
    transactions = transactions,
    novelPreferences = novelPreferences,
)

/** Runs the real [BackupRestorer] over the backup file [file], as another app may have written it. */
suspend fun restoreFile(
    file: ByteArray,
    options: RestoreOptions,
    categoriesRestorer: CategoriesRestorer = mockk(relaxed = true),
    mangaRestorer: MangaRestorer = mockk(relaxed = true),
    novelRestorer: NovelRestorer = mockk(relaxed = true),
    sourceManager: SourceManager = mockk(relaxed = true),
    stubSourceRepository: StubSourceRepository = mockk(relaxed = true),
    novelSourceManager: NovelSourceManager = mockk(relaxed = true),
    alignGroupCategories: AlignGroupCategories = mockk(relaxed = true),
    manualOrder: LibraryManualOrderRepository = FakeLibraryManualOrderRepository(),
    restoreExtensionInstaller: RestoreExtensionInstaller = mockk(relaxed = true),
    trusted: ApprovedRepos = ApprovedRepos(),
    combineLocalVolumes: CombineLocalVolumes = mockk(relaxed = true),
    novelFonts: NovelFontManager = mockk(relaxed = true),
    preferenceRestorer: PreferenceRestorer = mockk(relaxed = true),
    gatherGroupViewerFlags: GatherGroupViewerFlags = mockk(relaxed = true),
    // Where the restore writes its error log; a test whose restore records an error passes a temporary folder.
    cacheDir: File? = null,
    restoreHiddenEntries: RestoreHiddenEntries = mockk(relaxed = true),
    restoreCategoryOrder: RestoreCategoryOrder = mockk(relaxed = true),
    transactions: Transactions = PassThroughTransactions,
    // None writes this run's report to a temporary folder deleted once it ends.
    restoreReport: RestoreReportStore? = null,
    restoreReviewRows: RestoreReviewRows = mockk(relaxed = true),
    novelPreferences: NovelPreferences = NovelPreferences(InMemoryPreferenceStore()),
) {
    val reportFolder = if (restoreReport == null) createTempDirectory("restore-report").toFile() else null
    val uri = mockk<Uri>()
    val context = mockk<Context>(relaxed = true) {
        if (cacheDir != null) every { externalCacheDir } returns cacheDir
        every { contentResolver.openInputStream(uri) } answers {
            file.inputStream()
        }
    }
    try {
        BackupRestorer(
            notifier = mockk(relaxed = true),
            isSync = false,
            context = context,
            downloadCache = mockk(relaxed = true),
            categoriesRestorer = categoriesRestorer,
            preferenceRestorer = preferenceRestorer,
            mangaRestorer = mangaRestorer,
            parser = ProtoBuf,
            sourceManager = sourceManager,
            stubSourceRepository = stubSourceRepository,
            novelSourceManager = novelSourceManager,
            novelRestorer = novelRestorer,
            feedRestorer = mockk(relaxed = true),
            reconcileMergedChapters = mockk<ReconcileMergedChapters> {
                coEvery { afterPass<Unit>(any()) } coAnswers { firstArg<suspend () -> Unit>().invoke() }
            },
            novelDownloadCache = mockk(relaxed = true),
            novelPreferences = novelPreferences,
            adultContentChecker = mockk {
                coEvery { adultIdsAmong(any()) } returns emptySet()
                coEvery { adultNovelIdsAmong(any()) } returns emptySet()
            },
            transactions = transactions,
            reikaiLibraryPreferences = ReikaiLibraryPreferences(InMemoryPreferenceStore()),
            alignGroupCategories = alignGroupCategories,
            gatherGroupViewerFlags = gatherGroupViewerFlags,
            restoreExtensionInstaller = restoreExtensionInstaller,
            restoreInstallSources = mockk(relaxed = true),
            manualOrder = manualOrder,
            novelFonts = novelFonts,
            combineLocalVolumes = combineLocalVolumes,
            restoreHiddenEntries = restoreHiddenEntries,
            restoreCategoryOrder = restoreCategoryOrder,
            restoreReport = restoreReport ?: restoreReportStore(reportFolder!!),
            restoreReviewRows = restoreReviewRows,
        ).restore(uri, options, trusted)
    } finally {
        reportFolder?.deleteRecursively()
    }
}

/** A report store writing under [folder], as a run's would under no-backup files. */
fun restoreReportStore(folder: File) =
    RestoreReportStore(mockk { every { noBackupFilesDir } returns folder })
