package reikai.data.backup

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import reikai.domain.backup.RestoreReviewRow
import reikai.domain.backup.RestoreReviewRows
import reikai.domain.library.StoredType
import reikai.domain.source.SourceKey
import tachiyomi.data.Database

@Inject
@ContributesBinding(AppScope::class)
class RestoreReviewRowsImpl(private val database: Database) : RestoreReviewRows {
    override suspend fun favorites(type: StoredType, limit: Long, maxTextBytes: Long): List<RestoreReviewRow> =
        when (type) {
            StoredType.MANGA ->
                database.restore_review_rowsQueries
                    .mangaRestoreReviewRows(maxTextBytes, limit) { id, source, title, author, blocked, favoriteAt ->
                        RestoreReviewRow(
                            id,
                            SourceKey.Manga(source),
                            title.boundedText(),
                            author.boundedText(),
                            blocked,
                            favoriteAt,
                        )
                    }
                    .awaitAsList()
            StoredType.NOVELS ->
                database.restore_review_rowsQueries
                    .novelRestoreReviewRows(maxTextBytes, limit) { id, source, title, author, blocked, favoriteAt ->
                        RestoreReviewRow(
                            id,
                            source.boundedText()?.let { SourceKey.Novel(it) },
                            title.boundedText(),
                            author.boundedText(),
                            blocked,
                            favoriteAt,
                        )
                    }
                    .awaitAsList()
        }

    override suspend fun maxId(type: StoredType): Long = when (type) {
        StoredType.MANGA -> database.restore_review_rowsQueries.mangaMaxId().awaitAsOne()
        StoredType.NOVELS -> database.restore_review_rowsQueries.novelMaxId().awaitAsOne()
    }
}

// The query prefixes text that fits with 'x' and returns '' for text too long to read.
private fun String.boundedText(): String? = takeIf { it.isNotEmpty() }?.substring(1)
