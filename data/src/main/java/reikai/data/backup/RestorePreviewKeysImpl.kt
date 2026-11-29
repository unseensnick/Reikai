package reikai.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsOne
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import reikai.domain.backup.RestorePreviewKeys
import tachiyomi.data.Database

@Inject
@ContributesBinding(AppScope::class)
class RestorePreviewKeysImpl(private val database: Database) : RestorePreviewKeys {

    override suspend fun mangaOnDevice(source: Long, urls: List<String>): Int =
        database.restore_previewQueries.countMangaOnDevice(source, urls).awaitAsOne().toInt()

    override suspend fun novelsOnDevice(source: String, urls: List<String>): Int =
        database.restore_previewQueries.countNovelsOnDevice(source, urls).awaitAsOne().toInt()
}
