package reikai.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsOne
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import reikai.data.readInChunks
import reikai.domain.backup.RestorePreviewKeys
import tachiyomi.data.Database

@Inject
@ContributesBinding(AppScope::class)
class RestorePreviewKeysImpl(private val database: Database) : RestorePreviewKeys {

    override suspend fun mangaOnDevice(source: Long, urls: Collection<String>): Int = readInChunks(urls) {
        listOf(database.restore_previewQueries.countMangaOnDevice(source, it).awaitAsOne())
    }.sum().toInt()

    override suspend fun novelsOnDevice(source: String, urls: Collection<String>): Int = readInChunks(urls) {
        listOf(database.restore_previewQueries.countNovelsOnDevice(source, it).awaitAsOne())
    }.sum().toInt()
}
