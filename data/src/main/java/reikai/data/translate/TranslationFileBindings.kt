package reikai.data.translate

import app.cash.sqldelight.Query
import app.cash.sqldelight.async.coroutines.awaitAsList
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import tachiyomi.data.Database
import java.util.concurrent.atomic.AtomicLong

/** Only releases that have entered recovery or reused another release's address need a binding. */
@Inject
@SingleIn(AppScope::class)
class TranslationFileBindings(database: Database) {
    private val queries = database.translation_file_bindingQueries
    private val bindings = queries.fileBindings { manga, novel, owner, address ->
        val type = if (manga == null) StoredType.NOVELS else StoredType.MANGA
        CachedChapter(type, owner, manga ?: checkNotNull(novel)) to address
    }
    private val revision = AtomicLong()

    @Volatile
    private var index: Pair<Long, Map<CachedChapter, String>>? = null

    init {
        bindings.addListener(Query.Listener { revision.incrementAndGet() })
    }

    // Chapter lists and readers share one lookup. A refresh committed during the read invalidates
    // that snapshot too, since its revision was taken before the query.
    suspend fun addresses(): Map<CachedChapter, String> {
        val version = revision.get()
        return index?.takeIf { it.first == version }?.second
            ?: bindings.awaitAsList().toMap().also { index = version to it }
    }

    // Only legacy series.json records need their URL keys projected onto the current listing.
    suspend fun activeLinks(type: StoredType, owner: Long): Map<String, String> = when (type) {
        StoredType.MANGA -> queries.mangaFileLinks(owner, ::Pair)
        StoredType.NOVELS -> queries.novelFileLinks(owner, ::Pair)
    }.awaitAsList().toMap()
}
