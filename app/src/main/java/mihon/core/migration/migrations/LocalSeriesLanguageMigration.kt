package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import logcat.LogPriority
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import mihon.domain.source.interactor.UpdateMangaFromRemote
import reikai.data.local.localRoot
import reikai.domain.library.StoredType
import reikai.domain.novel.NovelRepository
import reikai.novel.local.LocalNovelSource
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.isLocal

/**
 * One-time read of every local series in the library, of both types, so each picks up the language its
 * files name, which is otherwise captured only by a details read. Goes through each local source's own
 * details read (the manga memo, the novel language table). The migration only marks the read owed, since startup
 * waits on the chain and a large local library is slow; App runs [readOwed] after the chain at every launch, and the
 * mark clears only once every series was tried, so a kill part way, or a local folder that cannot be reached yet,
 * has them read again.
 */
@Inject
@ContributesIntoSet(AppScope::class)
class LocalSeriesLanguageMigration(
    private val mangaRepository: MangaRepository,
    private val novelRepository: NovelRepository,
    private val updateMangaFromRemote: UpdateMangaFromRemote,
    private val localNovelSource: LocalNovelSource,
    private val storageManager: StorageManager,
    preferenceStore: PreferenceStore,
) : Migration {
    // Moved up from 206, a number a 0.5 hotfix can ship as: an upgrade from it would skip this. Running twice is safe.
    override val version: Float = 216f

    private val owed = preferenceStore.getBoolean(Preference.appStateKey("local_series_language_owed"), false)

    override suspend fun invoke(migrationContext: MigrationContext): Boolean {
        owed.set(true)
        return true
    }

    suspend fun readOwed() {
        if (!owed.get()) return
        val manga = mangaRepository.getFavorites().filter { it.isLocal() }
        val novels = novelRepository.getFavorites().filter { LocalNovelSource.isLocal(it.source) }
        if (manga.isNotEmpty() && storageManager.localRoot(StoredType.MANGA) == null) return
        if (novels.isNotEmpty() && storageManager.localRoot(StoredType.NOVELS) == null) return
        // Failures are logged inside, and one series failing leaves the rest to run.
        manga.forEach {
            val _ = updateMangaFromRemote(it, fetchDetails = true)
        }
        novels.forEach { novel ->
            runCatchingCancellable { localNovelSource.parseNovel(novel.url) }
                // Its message can name the folder, which is the title
                .onFailure {
                    logcat(LogPriority.ERROR) {
                        "Reading local novel ${novel.id} failed: ${it.javaClass.simpleName}"
                    }
                }
        }
        owed.set(false)
    }
}
