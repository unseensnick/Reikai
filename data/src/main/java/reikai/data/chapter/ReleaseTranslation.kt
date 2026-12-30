package reikai.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsOne
import reikai.data.toDbValue
import reikai.domain.library.StoredType
import tachiyomi.data.Database
import java.util.UUID

/** Only the live edition uses its URL. Park a retained edition's settings under its portable
 * release key so the same backup maps still identify them after a restore. */
internal suspend fun Database.moveReleaseTranslation(type: StoredType, row: ReleaseRow, url: String, at: Long?) {
    if (row.translated == 0L && at != null) return
    val queries = release_lifecycleQueries
    val retained = if (row.since != null || at != null) {
        val key = row.key ?: when (type) {
            StoredType.MANGA -> queries.mangaTranslationKey(row.id)
            StoredType.NOVELS -> queries.novelTranslationKey(row.id)
        }.awaitAsOne()
        // Match char(1) in reviewManga and reviewNovel. A URL cannot contain a raw control character.
        "\u0001$key"
    } else {
        null
    }
    val origin = if (row.since == null) row.url else checkNotNull(retained)
    val destination = if (at == null) url else checkNotNull(retained)
    if (origin == destination) return
    val kind = type.toDbValue()
    // Any live target has already been retained. Remaining receipts belong to no known
    // release. Keep them together and off the live URL even when the incoming row is empty.
    if (queries.hasReleaseTranslation(kind, row.owner, destination).awaitAsOne()) {
        val orphan = "\u0002${UUID.randomUUID()}:$destination"
        queries.relocateTranslation(orphan, kind, row.owner, destination).await()
    }
    if (row.translated != 0L) {
        queries.relocateTranslation(destination, kind, row.owner, origin).await()
    }
}
