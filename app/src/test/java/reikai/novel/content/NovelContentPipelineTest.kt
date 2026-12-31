package reikai.novel.content

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.novel.NovelPreferences
import reikai.domain.novel.NovelRenderingMode
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.novel.source.EmptyChapterException
import reikai.novel.source.NovelChapterTextLoader
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.novel.source.testChapterTextCache
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import kotlin.time.Instant

/**
 * The pipeline's own guarantees. The plain-text case is the one that matters most: a chapter whose
 * URL ends in `.txt` skips sanitisation by design, so whatever renders it owes the escaping, and a
 * source picks its own chapter URLs.
 */
class NovelContentPipelineTest {

    /** The WebView mode: its target keeps a chapter's own styling, which the native one never does. */
    private val webView =
        InMemoryPreference("ln_reader_rendering_mode", NovelRenderingMode.WEBVIEW, NovelRenderingMode.NATIVE)

    /**
     * Seeded through the constructor: `InMemoryPreferenceStore.set` is invisible to the next `get`, so
     * a stage switched on with `set` would look off and the test would pass against a deleted stage.
     */
    private fun preferencesWith(vararg seeded: InMemoryPreference<*>) =
        NovelPreferences(InMemoryPreferenceStore(sequenceOf(webView, *seeded)))

    private val preferences = preferencesWith()

    /**
     * Built through `from`, the only constructor a production path uses, so a case named "by default"
     * reads the preference defaults a fresh install gets rather than the data-class ones, which nothing
     * in the app reads.
     */
    private fun config(chapterUrl: String?, preferences: NovelPreferences = this.preferences) =
        NovelContentConfig.from(preferences, chapterUrl = chapterUrl, chapterName = "Chapter 1")

    @Test
    fun `a find-and-replace rule reaches the chapter`() = runTest {
        val rule = """[{"title":"t","pattern":"badger","replacement":"otter","isRegex":false}]"""
        val seeded = preferencesWith(InMemoryPreference("ln_reader_regex_replacements", rule, "[]"))

        val processed = NovelContentPipeline.process("<p>a badger appears</p>", config("/book/ch1.html", seeded))

        processed.text shouldContain "otter"
        processed.text shouldNotContain "badger"
    }

    /** A local book's text reaches here straight from its file, with no adapter to strip it first. */
    @Test
    fun `a control character no page can show is dropped`() = runTest {
        NovelContentPipeline.process("<p>a\u0001b</p>", config("/book/ch1.html")).text shouldContain "ab"
    }

    @Test
    fun `a cancelled load stops inside a find-and-replace rule`() = runTest {
        val rule = """[{"title":"t","pattern":"b","replacement":"c","isRegex":true}]"""
        val seeded = preferencesWith(InMemoryPreference("ln_reader_regex_replacements", rule, "[]"))

        shouldThrow<CancellationException> {
            NovelContentPipeline.process("<p>${"a".repeat(100_000)}</p>", config("/book/ch1.html", seeded)) { false }
        }
    }

    @Test
    fun `hide chapter title removes the chapter's heading`() = runTest {
        val seeded = preferencesWith(InMemoryPreference("ln_reader_hide_chapter_title", true, false))

        val processed = NovelContentPipeline.process("<h1>Chapter 1</h1><p>Body.</p>", config("/book/ch1.html", seeded))

        processed.text shouldNotContain "<h1>"
    }

    @Test
    fun `remove extra spacing collapses a source's stacked breaks`() = runTest {
        val seeded = preferencesWith(InMemoryPreference("ln_reader_remove_extra_spacing", true, false))

        val processed = NovelContentPipeline.process("<p>One<br><br><br><br>Two</p>", config("/book/ch1.html", seeded))

        processed.text shouldContain "One<br><br>Two"
    }

    /** Spacing runs first, so a rule sees the markup the reader shows rather than the source's padding. */
    @Test
    fun `a find-and-replace rule sees the chapter after extra spacing is removed`() = runTest {
        val rule = """[{"title":"t","pattern":"One<br><br>Two","replacement":"joined","isRegex":false}]"""
        val seeded = preferencesWith(
            InMemoryPreference("ln_reader_remove_extra_spacing", true, false),
            InMemoryPreference("ln_reader_regex_replacements", rule, "[]"),
        )

        val processed = NovelContentPipeline.process("<p>One<br><br><br><br>Two</p>", config("/book/ch1.html", seeded))

        processed.text shouldContain "joined"
    }

    @Test
    fun `auto-split breaks a wall of text into paragraphs`() = runTest {
        val seeded = preferencesWith(
            InMemoryPreference("ln_reader_auto_split_text", true, false),
            InMemoryPreference("ln_reader_auto_split_word_count", 20, 50),
        )
        val wall = (1..6).joinToString(" ") { List(20) { "Word" }.joinToString(" ") + "." }

        val processed = NovelContentPipeline.process("<p>$wall</p>", config("/book/ch1.html", seeded))

        // Breaks rather than paragraph tags, so a split stays valid inside a div-based chapter.
        processed.text shouldContain "<br><br>"
    }

    /** A full stop followed by a lower-case letter is not a sentence end, so lowercasing first left no break. */
    @Test
    fun `auto-split still breaks a wall of text that force lowercase changes`() = runTest {
        val seeded = preferencesWith(
            InMemoryPreference("ln_reader_auto_split_text", true, false),
            InMemoryPreference("ln_reader_auto_split_word_count", 20, 50),
        )
        val wall = (1..6).joinToString(" ") { List(20) { "Word" }.joinToString(" ") + "." }

        val processed = NovelContentPipeline.process(
            "<p>$wall</p>",
            config("/book/ch1.html", seeded).copy(forceLowercase = true),
        )

        processed.text shouldContain "<br><br>"
    }

    @Test
    fun `a plain-text chapter is reported as plain text so a sink knows to escape it`() = runTest {
        val processed = NovelContentPipeline.process("<script>evil()</script>", config("/book/ch1.txt"))

        processed.isPlainText shouldBe true
    }

    @Test
    fun `plain text rendered for an HTML sink has its markup escaped`() {
        val html = NovelHtmlUtils.plainTextToHtml("<script>evil()</script>")

        html shouldNotContain "<script>"
        html shouldContain "&lt;script&gt;"
    }

    /**
     * Paragraphs rather than one `pre` block: a `pre` renders in the browser's monospace default, so a
     * plain-text chapter ignored the font the reader had chosen.
     */
    @Test
    fun `a blank line in plain text starts a new paragraph`() {
        val html = NovelHtmlUtils.plainTextToHtml("First para.\n\nSecond para.")

        html shouldContain "<p>First para.</p>"
        html shouldContain "<p>Second para.</p>"
        html shouldNotContain "<pre"
    }

    /**
     * As a `br` rather than a newline: a WebView shows a bare newline because the stylesheet puts the
     * paragraph in `pre-wrap`, and the text renderer collapses it to a space, so the two laid the same
     * chapter out differently.
     */
    @Test
    fun `a single line break stays inside its paragraph`() {
        val html = NovelHtmlUtils.plainTextToHtml("One line\nnext line")

        html shouldContain "<p>One line<br>next line</p>"
    }

    /**
     * Found on device: with the chapter's own styling turned off, the sanitiser's Jsoup round-trip
     * pretty-printed the document and collapsed the line breaks inside a plain-text paragraph.
     */
    @Test
    fun `stripping chapter styling does not reflow the chapter`() {
        val input = NovelHtmlUtils.plainTextToHtml("First line\nsecond line")

        val stripped = NovelHtmlUtils.sanitizeForRender(
            input,
            target = RenderTarget.WEB_VIEW,
            keepEmbeddedCss = false,
            keepEmbeddedJs = false,
            blockMedia = false,
        )

        stripped shouldContain "First line<br>second line"
    }

    /** In the pipeline rather than one renderer, so both reading modes show the same paragraphs. */
    @Test
    fun `a blank line in an HTML chapter with no paragraphs starts a new paragraph`() = runTest {
        val processed = NovelContentPipeline.process("Para <b>one</b>.\n\nPara two.", config("/book/ch1"))

        processed.text shouldBe "<p>Para <b>one</b>.</p><p>Para two.</p>"
    }

    @Test
    fun `a chapter that has its own paragraphs keeps them as they are`() = runTest {
        val processed = NovelContentPipeline.process("<p>One</p>\n\n<p class=\"x\">Two</p>", config("/book/ch1"))

        processed.text shouldBe "<p>One</p>\n\n<p class=\"x\">Two</p>"
    }

    @Test
    fun `a script block is stripped from an HTML chapter by default`() = runTest {
        val processed = NovelContentPipeline.process("<p>a</p><script>evil()</script>", config("/book/ch1.html"))

        processed.text shouldNotContain "evil()"
    }

    @Test
    fun `a chapter's own styling survives by default`() = runTest {
        val processed = NovelContentPipeline.process("<style>p{color:red}</style><p>a</p>", config("/book/ch1.html"))

        processed.text shouldContain "color:red"
    }

    /**
     * The loader is what both readers call, and both feed an HTML document, so it owes the escaping
     * the pipeline deliberately leaves undone. A source picks its own chapter URLs, so the `.txt`
     * extension that reaches this branch is not the user's choice.
     */
    @Test
    fun `the loader escapes a plain-text chapter before a reader renders it`() = runTest {
        val source = mockk<NovelSource> {
            every { site } returns "https://example.test"
            coEvery { parseChapter(any()) } returns "<script>evil()</script>"
        }
        // Stubbed outside the mockk block: a bare `get(any())` inside one binds to MockK's own get.
        val sourceManager = mockk<NovelSourceManager>().also { coEvery { it.get(any()) } returns source }
        val loader = NovelChapterTextLoader(
            context = mockk(relaxed = true),
            novelRepo = mockk { coEvery { getById(any()) } returns Novel.create().copy(id = 1L, source = "s") },
            sourceManager = sourceManager,
            installer = mockk(relaxed = true),
            preferences = preferences,
            textCache = testChapterTextCache(),
            readDownloaded = { _, _, _ -> null },
        )

        val (html, _) = loader.load(own = null, chapter = chapter(url = "/book/ch1.txt"))

        html shouldNotContain "<script>"
        html shouldContain "&lt;script&gt;"
    }

    @Test
    fun `a chapter the source returns empty fails its load rather than reading blank`() = runTest {
        val source = mockk<NovelSource> {
            every { site } returns "https://example.test"
            coEvery { parseChapter(any()) } returns "  "
        }
        val sourceManager = mockk<NovelSourceManager>().also { coEvery { it.get(any()) } returns source }
        val loader = NovelChapterTextLoader(
            context = mockk(relaxed = true),
            novelRepo = mockk { coEvery { getById(any()) } returns Novel.create().copy(id = 1L, source = "s") },
            sourceManager = sourceManager,
            installer = mockk(relaxed = true),
            preferences = preferences,
            textCache = testChapterTextCache(),
            readDownloaded = { _, _, _ -> null },
        )

        shouldThrow<EmptyChapterException> { loader.load(own = null, chapter = chapter(url = "/book/ch1.html")) }
    }

    @Test
    fun `a cancelled plugin load cancels the source resolve`() = runTest {
        val source = mockk<NovelSource> {
            every { site } returns "https://example.test"
        }
        val sourceManager = mockk<NovelSourceManager>().also { coEvery { it.get(any()) } returns source }
        val loader = NovelChapterTextLoader(
            context = mockk(relaxed = true),
            novelRepo = mockk { coEvery { getById(any()) } returns Novel.create().copy(id = 1L, source = "s") },
            sourceManager = sourceManager,
            installer = mockk { coEvery { ensureLoaded() } throws CancellationException("cancelled") },
            preferences = preferences,
            textCache = testChapterTextCache(),
            readDownloaded = { _, _, _ -> null },
        )

        shouldThrow<CancellationException> { loader.resolveSource(1L) }
    }

    @Test
    fun `force lowercase reaches the chapter`() {
        NovelContentPipeline.process("<p>Hello</p>", config("/book/ch1.html").copy(forceLowercase = true)).text shouldBe
            "<p>hello</p>"
    }

    private fun lowercased(raw: String) = NovelHtmlUtils.lowercaseText(raw)

    /** Attribute values are case-sensitive: a lowercased URL can point at a file that does not exist. */
    @Test
    fun `force lowercase lowercases the text and leaves an image address alone`() {
        val processed = lowercased("<p>Hello</p><img src=\"https://Example.com/Pic_01.JPG\">")

        processed shouldBe "<p>hello</p><img src=\"https://Example.com/Pic_01.JPG\">"
    }

    /** A downloaded chapter carries its pictures inline as base64, which lowercasing corrupts. */
    @Test
    fun `force lowercase keeps an inlined picture intact`() {
        val image = "<img src=\"data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAB\">"

        lowercased("<p>A</p>$image") shouldContain image
    }

    @Test
    fun `force lowercase leaves a script body unchanged`() {
        val script = "<script>document.getElementById('Main')</script>"

        lowercased("<p>A</p>$script") shouldContain script
    }

    /** Entity names are case-sensitive, and some have no lowercase twin at all. */
    @Test
    fun `force lowercase leaves an entity name as written`() {
        lowercased("<p>CAF&Eacute;</p>") shouldBe "<p>caf&Eacute;</p>"
    }

    /** A chapter on disk and a source with different text, so which one a load read shows in its output. */
    private fun sourceOrDownloadLoader(): NovelChapterTextLoader {
        val source = mockk<NovelSource> {
            every { site } returns "https://example.test"
            coEvery { parseChapter(any()) } returns "<p>from source</p>"
        }
        val sourceManager = mockk<NovelSourceManager>().also { coEvery { it.get(any()) } returns source }
        return NovelChapterTextLoader(
            context = mockk(relaxed = true),
            novelRepo = mockk { coEvery { getById(any()) } returns Novel.create().copy(id = 1L, source = "s") },
            sourceManager = sourceManager,
            installer = mockk(relaxed = true),
            preferences = preferences,
            textCache = testChapterTextCache(),
            readDownloaded = { _, _, _ -> "<p>downloaded</p>" },
        )
    }

    @Test
    fun `a load reads the downloaded copy when there is one`() = runTest {
        val (html, _) = sourceOrDownloadLoader().load(own = null, chapter = chapter(url = "/book/ch1.html"))

        html shouldContain "downloaded"
    }

    @Test
    fun `a load from the source skips the downloaded copy`() = runTest {
        val (html, _) = sourceOrDownloadLoader().load(
            own = null,
            chapter = chapter(url = "/book/ch1.html"),
            fromSource = true,
        )

        html shouldContain "from source"
    }

    private fun chapter(url: String) = NovelChapter(
        id = 1L,
        novelId = 1L,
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
