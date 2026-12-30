package reikai.novel.source

import eu.kanade.tachiyomi.source.model.Page
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.local.LocalNovelSource
import reikai.util.messagesLogged
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import java.io.File
import kotlin.time.Instant

class NovelChapterTextCacheTest {

    /** What the source answers now, so a load shows whether it asked the source or read the cache. */
    private var answer = "<p>first answer</p>"
    private var site = "https://example.test"

    private val chapterCache = testChapterCache()
    private val cache = testChapterTextCache(chapterCache)

    @Test
    fun `broken cache entries do not log the JSON input`(@TempDir dir: File) {
        val marker = "https://example.test/private-chapter"
        val log = messagesLogged {
            runTest {
                val store = testChapterCache(root = dir, scope = backgroundScope)
                val manga = Chapter.create().copy(mangaId = 1L, url = "/book")
                store.putPageList(manga, listOf(Page(0, marker)))
                val file = dir.resolve("chapter_cache/pages").walk().single { it.isFile && marker in it.readText() }
                file.writeText(file.readText().substringBeforeLast(marker) + marker)
                store.getPageList(manga) shouldBe null

                val novel = chapter(novelId = 1L)
                store.putText("${novel.novelId}/${novel.id}/${novel.url}", """{"text":"$marker""")
                testChapterTextCache(store).get(novel) shouldBe null
            }
        }
        log.any { "Failed to read page list" in it } shouldBe true
        log.any { "Failed to read cached novel" in it } shouldBe true
        log.any { marker in it } shouldBe false
    }

    private fun loader(sourceId: String = "s"): NovelChapterTextLoader {
        val source = mockk<NovelSource> {
            every { site } answers { this@NovelChapterTextCacheTest.site }
            coEvery { parseChapter(any()) } answers { answer }
        }
        val sourceManager = mockk<NovelSourceManager>().also { coEvery { it.get(any()) } returns source }
        return NovelChapterTextLoader(
            context = mockk(relaxed = true),
            novelRepo = mockk {
                coEvery { getById(any()) } answers
                    { Novel.create().copy(id = firstArg(), source = sourceId) }
            },
            sourceManager = sourceManager,
            installer = mockk(relaxed = true),
            preferences = NovelPreferences(InMemoryPreferenceStore()),
            textCache = cache,
            readDownloaded = { _, _, _ -> null },
        )
    }

    @Test
    fun `a new chapter at the link of one read before is fetched`() = runTest {
        val old = chapter(novelId = 1L)
        val _ = loader().load(own = null, chapter = old)
        answer = "<p>the next chapter</p>"

        val (html, _) = loader().load(own = null, chapter = old.copy(id = old.id + 1))
        html shouldBe answer
    }

    /** A new loader, as a new reading session builds, so only the disk cache can carry the text over. */
    @Test
    fun `a chapter opened again in a new session reads the text fetched before`() = runTest {
        val _ = loader().load(own = null, chapter = chapter(novelId = 1L))
        answer = "<p>second answer</p>"

        val (html, _) = loader().load(own = null, chapter = chapter(novelId = 1L))

        html shouldContain "first answer"
    }

    @Test
    fun `a load from the source replaces the cached text`() = runTest {
        val _ = loader().load(own = null, chapter = chapter(novelId = 1L))
        answer = "<p>second answer</p>"
        val _ = loader().load(own = null, chapter = chapter(novelId = 1L), fromSource = true)

        val (html, _) = loader().load(own = null, chapter = chapter(novelId = 1L))

        html shouldContain "second answer"
    }

    @Test
    fun `a cached chapter keeps the source site its links resolve against`() = runTest {
        val _ = loader().load(own = null, chapter = chapter(novelId = 1L))
        site = "https://moved.test"

        val (_, baseUrl) = loader().load(own = null, chapter = chapter(novelId = 1L))

        baseUrl.orEmpty() shouldContain "example.test"
    }

    /** A local book can be replaced under the same path, and the old text must not outlive it. */
    @Test
    fun `a local chapter is read from its book every time`() = runTest {
        val _ = loader(LocalNovelSource.ID).load(own = null, chapter = chapter(novelId = 1L))
        answer = "<p>second answer</p>"

        val (html, _) = loader(LocalNovelSource.ID).load(own = null, chapter = chapter(novelId = 1L))

        html shouldContain "second answer"
    }

    /** Two sources can use the same chapter path, so the cache keys on the novel as well. */
    @Test
    fun `another novel's chapter at the same path is not read from the cache`() = runTest {
        val _ = loader().load(own = null, chapter = chapter(novelId = 1L))
        answer = "<p>second answer</p>"

        val (html, _) = loader().load(own = null, chapter = chapter(novelId = 2L))

        html shouldContain "second answer"
    }

    /** The text a source answered badly is dropped when asked for again, as manga drops its pages first. */
    @Test
    fun `a failed load from the source leaves no cached text behind`() = runTest {
        val _ = loader().load(own = null, chapter = chapter(novelId = 1L))
        answer = ""
        shouldThrow<EmptyChapterException> {
            loader().load(own = null, chapter = chapter(novelId = 1L), fromSource = true)
        }
        answer = "<p>second answer</p>"

        val (html, _) = loader().load(own = null, chapter = chapter(novelId = 1L))

        html shouldContain "second answer"
    }

    /** Without a separator, novel 1's path "2/ch.html" and novel 12's "/ch.html" make the same key. */
    @Test
    fun `a novel whose id runs into another's chapter path is not read from its cache`() = runTest {
        val _ = loader().load(own = null, chapter = chapter(novelId = 1L, url = "2/ch.html"))
        answer = "<p>second answer</p>"

        val (html, _) = loader().load(own = null, chapter = chapter(novelId = 12L, url = "/ch.html"))

        html shouldContain "second answer"
    }

    /** Texts have a store of their own, so a chapter's key can be anything a manga's page list uses. */
    @Test
    fun `a novel chapter's text leaves a manga chapter's cached pages alone`() = runTest {
        val mangaChapter = Chapter.create().copy(mangaId = 1L, url = "/book/ch1.html")
        chapterCache.putPageList(mangaChapter, listOf(Page(0, "https://example.test/1")))

        chapterCache.putText("1/book/ch1.html", "x")

        chapterCache.getPageList(mangaChapter)?.map { it.url } shouldBe listOf("https://example.test/1")
    }

    @Test
    fun `clearing the chapter cache clears novel text too`() = runTest {
        val novelChapter = chapter(novelId = 1L)
        cache.put(novelChapter, CachedChapterText("x", null))

        chapterCache.clear()

        cache.get(novelChapter) shouldBe null
    }

    private fun chapter(novelId: Long, url: String = "/book/ch1.html") = NovelChapter(
        id = novelId,
        novelId = novelId,
        url = url,
        name = "Chapter 1",
        read = false,
        bookmark = false,
        lastTextProgress = 0L,
        chapterNumber = 1.0,
        sourceOrder = 0L,
        dateFetch = Instant.fromEpochMilliseconds(0L),
        dateUpload = null,
        page = "",
    )
}
