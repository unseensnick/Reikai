package reikai.data.translate

import app.cash.sqldelight.Query
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOne
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.library.StoredType
import reikai.domain.translate.CachedChapter
import tachiyomi.data.Database
import java.util.concurrent.atomic.AtomicLong

/** A release beside the address its translation files stand under ([at]), null for its own link. */
data class FilePlace(val id: Long, val url: String, val name: String, val live: Boolean, val at: String?) {
    val address get() = at ?: url
}

/** Only releases that have entered recovery or reused another release's address need a binding. */
@Inject
@SingleIn(AppScope::class)
class TranslationFileBindings(private val database: Database) {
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

    suspend fun places(type: StoredType, owner: Long): List<FilePlace> = when (type) {
        StoredType.MANGA -> queries.mangaPlaces(owner, ::FilePlace)
        StoredType.NOVELS -> queries.novelPlaces(owner, ::FilePlace)
    }.awaitAsList()

    /** A title's source and address, null once it is gone. */
    suspend fun series(type: StoredType, owner: Long): Pair<String, String>? = when (type) {
        StoredType.MANGA -> queries.mangaSeries(owner) { source, url -> source.toString() to url }
        StoredType.NOVELS -> queries.novelSeries(owner, ::Pair)
    }.awaitAsOneOrNull()

    /** The titles with a release whose files stand elsewhere. */
    suspend fun owners(): List<Pair<StoredType, Long>> =
        queries.boundOwners { manga, owner -> typeOf(manga) to owner }.awaitAsList()

    private fun typeOf(manga: Boolean) = if (manga) StoredType.MANGA else StoredType.NOVELS

    /** Points each release at its new address, unless it changed or another took that address since it was read. */
    suspend fun adopt(type: StoredType, owner: Long, moves: Map<FilePlace, String>) = database.transaction {
        val now = places(type, owner)
        // What one of them leaves another may take
        val taken = now.filterNot(moves::containsKey).mapTo(HashSet()) { it.address }
        for ((place, address) in moves) {
            if (place !in now || !taken.add(address)) continue
            when (type) {
                StoredType.MANGA -> queries.restoreMangaBinding(place.id, owner, address)
                StoredType.NOVELS -> queries.restoreNovelBinding(place.id, owner, address)
            }
        }
    }

    // Only legacy series.json records need their URL keys projected onto the current listing.
    suspend fun activeLinks(type: StoredType, owner: Long): Map<String, String> = when (type) {
        StoredType.MANGA -> queries.mangaFileLinks(owner, ::Pair)
        StoredType.NOVELS -> queries.novelFileLinks(owner, ::Pair)
    }.awaitAsList().toMap()
}
