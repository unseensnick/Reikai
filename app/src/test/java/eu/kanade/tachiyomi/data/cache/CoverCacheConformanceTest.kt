package eu.kanade.tachiyomi.data.cache

import android.content.Context
import eu.kanade.domain.manga.model.hasCustomCover
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.entry.EntryId
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.hasCustomCover
import reikai.util.idleAppScope
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream

/**
 * The cover cache's set, delete and custom-cover check as each content type calls them: manga through
 * upstream's Manga overloads, novels through the entry-keyed ones. Both must write, clear and find the
 * same files.
 */
class CoverCacheConformanceTest {

    @TempDir
    lateinit var dir: File

    private fun cache() = CoverCache(idleAppScope(), context())

    // Unconfined, so the custom cover index is built inside the constructor
    private fun indexedCache() = CoverCache(CoroutineScope(Dispatchers.Unconfined), context())

    private fun context() = mockk<Context> {
        every { getExternalFilesDir(any()) } answers { File(dir, firstArg<String>()).apply { mkdirs() } }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `setting a custom cover writes the entry's custom cover file`(type: CoverType) {
        val cache = cache()

        type.set(cache, "x".byteInputStream())

        cache.getCustomCoverFile(type.id).readText() shouldBe "x"
    }

    /** As a picture from a cloud drive does when the connection drops. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `a picture that stops arriving leaves the custom cover already there`(type: CoverType) {
        val cache = cache()
        type.set(cache, "old".byteInputStream())

        shouldThrow<IOException> { type.set(cache, cutShort()) }

        cache.getCustomCoverFile(type.id).readText() shouldBe "old"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `a first custom cover that stops arriving leaves none`(type: CoverType) {
        val cache = cache()

        shouldThrow<IOException> { type.set(cache, cutShort()) }

        cache.getCustomCoverFile(type.id).exists() shouldBe false
    }

    private fun cutShort() = SequenceInputStream(
        "n".byteInputStream(),
        object : InputStream() {
            override fun read(): Int = throw IOException("connection lost")
        },
    )

    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `deleting with the custom cover removes both the cached and the custom cover`(type: CoverType) {
        val cache = cache()
        cache.getCoverFile(THUMBNAIL)!!.writeText("x")
        cache.getCustomCoverFile(type.id).writeText("x")

        type.delete(cache) shouldBe 2
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `a custom cover set for the entry is seen as set`(type: CoverType) {
        val cache = cache()

        type.set(cache, "x".byteInputStream())

        type.has(cache) shouldBe true
    }

    /** Both entries have id 5, so this is the namespacing that keeps a manga and a novel apart. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `the other type's custom cover under the same id is not the entry's`(type: CoverType) {
        val cache = cache()

        types().single { it.toString() != type.toString() }.set(cache, "x".byteInputStream())

        type.has(cache) shouldBe false
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `a custom cover already on disk is in the index`(type: CoverType) {
        cache().getCustomCoverFile(type.id).writeText("x")

        type.has(indexedCache()) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `a custom cover set once indexed is seen as set`(type: CoverType) {
        val cache = indexedCache()

        type.set(cache, "x".byteInputStream())

        type.has(cache) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `a custom cover deleted once indexed is no longer seen`(type: CoverType) {
        val cache = indexedCache()
        type.set(cache, "x".byteInputStream())

        val _ = type.delete(cache)

        type.has(cache) shouldBe false
    }

    /** A cover-key migration moves the file itself, past the cache's own set and delete. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("types")
    fun `a custom cover moved in behind the index is seen once reindexed`(type: CoverType) {
        val cache = indexedCache()
        val file = cache.getCustomCoverFile(type.id).apply { writeText("x") }

        cache.reindexCustomCovers(file)

        type.has(cache) shouldBe true
    }

    class CoverType(
        private val name: String,
        val id: EntryId,
        val set: (CoverCache, java.io.InputStream) -> Unit,
        val delete: (CoverCache) -> Int,
        val has: (CoverCache) -> Boolean,
    ) {
        override fun toString() = name
    }

    companion object {
        private const val THUMBNAIL = "https://example.org/cover.jpg"
        private val manga = Manga.create().copy(id = 5L, thumbnailUrl = THUMBNAIL)

        @JvmStatic
        fun types() = listOf(
            CoverType(
                "manga",
                EntryId.Manga(5L),
                set = { cache, stream -> cache.setCustomCoverToCache(manga, stream) },
                delete = { it.deleteFromCache(manga, deleteCustomCover = true) },
                has = { manga.hasCustomCover(it) },
            ),
            CoverType(
                "novel",
                EntryId.Novel(5L),
                set = { cache, stream -> cache.setCustomCoverToCache(EntryId.Novel(5L), stream) },
                delete = { it.deleteFromCache(EntryId.Novel(5L), THUMBNAIL, deleteCustomCover = true) },
                has = { Novel.create().copy(id = 5L).hasCustomCover(it) },
            ),
        )
    }
}
