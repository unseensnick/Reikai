package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.restore.BackupRestorer
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.CategoriesRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.NovelRestorer
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.protobuf.ProtoBuf
import reikai.data.backup.ApprovedRepos
import reikai.data.backup.RestoreExtensionInstaller
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.merge.AlignGroupCategories
import reikai.domain.merge.ReconcileMergedChapters
import reikai.novel.source.NovelSourceManager
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.source.repository.StubSourceRepository
import tachiyomi.domain.source.service.SourceManager
import java.io.File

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
    restoreExtensionInstaller: RestoreExtensionInstaller = mockk(relaxed = true),
    trusted: ApprovedRepos = ApprovedRepos(),
) = restoreFile(
    ProtoBuf.encodeToByteArray(Backup.serializer(), backup),
    options,
    categoriesRestorer,
    mangaRestorer,
    novelRestorer,
    sourceManager,
    stubSourceRepository,
    novelSourceManager,
    alignGroupCategories,
    restoreExtensionInstaller = restoreExtensionInstaller,
    trusted = trusted,
)

/** [restoreEncoded] over a [file] already encoded, for one no [Backup] would encode to. */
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
    // Where the restore writes its error log; a test whose restore records an error passes a temporary folder.
    cacheDir: File? = null,
    restoreExtensionInstaller: RestoreExtensionInstaller = mockk(relaxed = true),
    trusted: ApprovedRepos = ApprovedRepos(),
) {
    val uri = mockk<Uri>()
    val context = mockk<Context>(relaxed = true) {
        if (cacheDir != null) every { externalCacheDir } returns cacheDir
        every { contentResolver.openInputStream(uri) } answers {
            file.inputStream()
        }
    }
    BackupRestorer(
        notifier = mockk(relaxed = true),
        isSync = false,
        context = context,
        downloadCache = mockk(relaxed = true),
        categoriesRestorer = categoriesRestorer,
        preferenceRestorer = mockk(relaxed = true),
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
        adultContentChecker = mockk {
            coEvery { adultIdsAmong(any()) } returns emptySet()
            coEvery { adultNovelIdsAmong(any()) } returns emptySet()
        },
        transactions = PassThroughTransactions,
        reikaiLibraryPreferences = ReikaiLibraryPreferences(InMemoryPreferenceStore()),
        alignGroupCategories = alignGroupCategories,
        restoreExtensionInstaller = restoreExtensionInstaller,
        restoreInstallSources = mockk(relaxed = true),
    ).restore(uri, options, trusted)
}
