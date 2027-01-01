package reikai.domain.recommendation

import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.junit.jupiter.api.Test

class RelatedMangaCacheTest {

    private fun candidates(vararg urls: String) = urls.map { url ->
        RelatedMangaCandidate(
            sourceId = 1L,
            manga = SManga.create().apply {
                this.url = url
                title = url
            },
            origin = RecommendationOrigin.SourceNative("source"),
        )
    }

    private val full = candidates("a", "b", "c")

    private fun pool(candidates: List<RelatedMangaCandidate>) = RelatedPool(candidates, emptyMap())

    @Test
    fun `a streamed snapshot of a refresh does not replace a complete pool`() {
        val cache = RelatedMangaCache()
        val _ = cache.put(ID, pool(full))
        val seeded = cache.get(ID)

        val _ = cache.put(ID, pool(candidates("x")), isComplete = false)

        cache.get(ID) shouldBeSameInstanceAs seeded
    }

    @Test
    fun `an empty refresh keeps the pool and its fetch time, so the next open retries`() {
        val cache = RelatedMangaCache()
        val _ = cache.put(ID, pool(full))
        val seeded = cache.get(ID)

        val _ = cache.put(ID, RelatedPool.EMPTY)

        cache.get(ID) shouldBeSameInstanceAs seeded
    }

    @Test
    fun `a complete refresh replaces the pool`() {
        val cache = RelatedMangaCache()
        val _ = cache.put(ID, pool(full))

        val _ = cache.put(ID, pool(candidates("x")))

        cache.get(ID)?.fullPool shouldBe candidates("x")
    }

    @Test
    fun `an empty result is stored when nothing was cached`() {
        val cache = RelatedMangaCache()

        val _ = cache.put(ID, RelatedPool.EMPTY)

        cache.get(ID)!!.fullPool.shouldBeEmpty()
    }

    /** A source given up on may answer next time, so its row is not what the next half hour shows. */
    @Test
    fun `a load cut short is asked for again on the next open`() {
        val cache = RelatedMangaCache()

        val entry = cache.put(ID, pool(candidates("a")).copy(isCutShort = true))

        cache.isFresh(entry) shouldBe false
    }

    @Test
    fun `a load cut short does not replace a fuller one`() {
        val cache = RelatedMangaCache()
        val _ = cache.put(ID, pool(candidates("a", "b")))

        val _ = cache.put(ID, pool(candidates("a")).copy(isCutShort = true))

        cache.get(ID)!!.fullPool.size shouldBe 2
    }

    private companion object {
        const val ID = 1L
    }
}
