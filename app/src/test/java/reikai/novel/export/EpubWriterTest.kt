package reikai.novel.export

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.w3c.dom.Element
import reikai.data.novel.toNovel
import reikai.novel.host.SourceNovel
import reikai.novel.local.LocalNovelPicture
import reikai.novel.local.LocalNovelSource
import reikai.novel.local.epub.EpubArchive
import reikai.novel.local.epub.EpubBook
import reikai.novel.local.epub.EpubChapters
import reikai.novel.local.inVolumeOrder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

class EpubWriterTest {

    private fun chapter(
        title: String,
        key: String,
        localPicture: suspend (String) -> LocalNovelPicture? = { null },
        html: suspend () -> String,
    ) = ExportChapter(key, localPicture) { ExportText(html(), title) }

    private val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 1, 2, 3)
    private val dataPng = "data:image/png;base64," + Base64.getEncoder().encodeToString(png)

    private val book = EpubExportBook(
        title = "A & B",
        author = "Someone",
        description = "About <it>",
        language = "en",
        genres = listOf("Fantasy"),
        identifier = "urn:reikai:novel:src:/test",
        cover = ExportPicture(png, "image/png"),
        chapters = listOf(
            chapter("Chapter 1", "c1") { "<p>One&nbsp;line<br>next</p><img src=\"$dataPng\" alt=\"pic\">" },
            chapter("Chapter 2", "c2") {
                "<p onclick=\"x()\">Two</p><script>bad()</script><img src=\"$dataPng\">"
            },
            chapter("Chapter 3", "c3") { "<p>Three</p><img src=\"https://example.com/x.png\">" },
        ),
    )

    private suspend fun written(
        writer: EpubWriter = EpubWriter(),
        book: EpubExportBook = this.book,
    ): Map<String, ByteArray> {
        val out = ByteArrayOutputStream()
        writer.write(book, out)
        val entries = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.forEach { entries[it.name] = zip.readBytes() }
        }
        return entries
    }

    @Test
    fun `the mimetype comes first and is stored uncompressed`() = runTest {
        val out = ByteArrayOutputStream()
        EpubWriter().write(book, out)
        val first = ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { it.nextEntry }

        (first.name to first.method) shouldBe ("mimetype" to ZipEntry.STORED)
    }

    @Test
    fun `every chapter and the contents are well-formed XML`() = runTest {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val malformed = written()
            .filterKeys { it.endsWith(".xhtml") || it.endsWith(".opf") || it.endsWith(".ncx") }
            .filterValues { runCatching { factory.newDocumentBuilder().parse(ByteArrayInputStream(it)) }.isFailure }
            .keys

        malformed shouldBe emptySet()
    }

    @Test
    fun `a picture used twice is written once`() = runTest {
        written().keys.count { it.startsWith("OEBPS/images/image-") } shouldBe 1
    }

    @Test
    fun `nothing that runs survives`() = runTest {
        val chapter = written().chapter(1).toString(Charsets.UTF_8)

        listOf("script", "onclick").filter { it in chapter } shouldBe emptyList()
    }

    @Test
    fun `a web picture is dropped, since the book cannot fetch it`() = runTest {
        written().chapter(2).toString(Charsets.UTF_8) shouldNotContain_ "example.com"
    }

    // A reader opening the book would fetch each one, telling the site the book was opened.
    @ParameterizedTest
    @ValueSource(
        strings = [
            "<picture><source srcset=\"https://track.example/x.png 1x\"><img src=\"DATA\"></picture>",
            "<video src=\"https://track.example/v.mp4\" poster=\"https://track.example/p.png\"></video>",
            "<video><source src=\"https://track.example/v.mp4\"><track src=\"https://track.example/t.vtt\"></video>",
            "<audio src=\"//track.example/a.mp3\"></audio>",
            "<p style=\"background:url('https://track.example/b.png') no-repeat\">x</p>",
            "<p style=\"background-image: URL( //track.example/c.png )\">x</p>",
            "<table background=\"https://track.example/t.png\"><tr><td>x</td></tr></table>",
            "<style>p { background: url(https://track.example/s.png) }</style><p>x</p>",
            "<picture><source srcset=\"a.png, https://track.example/x.png 2x\"><img src=\"DATA\"></picture>",
            "<picture><source srcset=\"a.png 1x,https://track.example/x.png 2x\"><img src=\"DATA\"></picture>",
            "<audio src=\"/\\track.example/a.mp3\"></audio>",
            "<audio src=\"ht&#10;tps://track.example/a.mp3\"></audio>",
            // Loaded by elements the reader's own prune drops whole
            "<svg><image href=\"https://track.example/s.png\" xlink:href=\"https://track.example/s.png\"/></svg>",
            "<object data=\"https://track.example/o\"></object><embed src=\"https://track.example/e\">",
            "<iframe src=\"https://track.example/i\"></iframe>",
            "<link rel=\"preload\" href=\"https://track.example/l.css\"><p>x</p>",
            "<meta http-equiv=\"refresh\" content=\"0;url=https://track.example/\"><p>x</p>",
        ],
    )
    fun `a chapter keeps no web address a reader would load`(html: String) = runTest {
        firstChapter(html.replace("DATA", dataPng)) shouldNotContain_ "track.example"
    }

    // A style can spell an address, or the function that loads it, in escapes
    @ParameterizedTest
    @ValueSource(
        strings = [
            """background:image-set("https://track.example/a.png" 1x)""",
            """background:-webkit-image-set('//track.example/a.png' 1x)""",
            """background:image-set(/* " */ "https://track.example/a.png" 1x)""",
            """background:src("https://track.example/a.png")""",
            """@import "https://track.example/a.css";""",
            """background:url(https\3a //track.example/a.png)""",
            """background:url("\68 ttps://track.example/a.png")""",
            """background:\75 rl(https://track.example/a.png)""",
            """background:u\52L(HtTpS://track.example/a.png)""",
            """background:url(\/\/track.example/a.png)""",
            """background:url("ht\a tps://track.example/a.png")""",
            """background:url(/\\track.example/a.png)""",
            """content:"a\"b";background:url(https://track.example/a.png)""",
            """content:"url(";background:url(https://track.example/a.png)""",
            """background:url("a.png" ")");background:url(https://track.example/a.png)""",
            """/* " */background:url(https://track.example/a.png)""",
            """background:url(data:image/png;base64,AA==),url(https://track.example/a.png)""",
        ],
    )
    fun `a style keeps no web address, however it is spelled`(style: String) = runTest {
        firstChapter("<p style=\"${style.replace("\"", "&quot;")}\">x</p>") shouldNotContain_ "track.example"
    }

    // What an XML parser reads back is what the book loads: it drops or turns to spaces what the chapter's text held
    @ParameterizedTest
    @ValueSource(
        strings = [
            "<p style=\"content:'\n';background:url(https://track.example/x);quotes:''\">x</p>",
            "<p style=\"content:'&#10;';background:url(https://track.example/x);quotes:''\">x</p>",
            "<p style=\"content:'&#13;';background:url(https://track.example/x);quotes:''\">x</p>",
            "<p style=\"content:'\u000C';background:url(https://track.example/x);quotes:''\">x</p>",
            "<p style=\"background:u\u0001rl(https://track.example/x)\">x</p>",
            "<p style=\"background:u&#1;rl(https://track.example/x)\">x</p>",
            "<p style=\"background:u\uFFFErl(https://track.example/x)\">x</p>",
            "<p style=\"background:u\uD800rl(https://track.example/x)\">x</p>",
            "<p style=\"background:url(ht\u0001tps://track.example/x)\">x</p>",
            "<video poster=\"ht\u0001tps://track.example/x\">x</video>",
            "<audio src=\"\u0001ht\u0002tps://track.example/x\">x</audio>",
            "<audio src=\"ht\uFFFFtps://track.example/x\">x</audio>",
            "<audio s\u0001rc=\"https://track.example/x\">x</audio>",
            "<table background=\"h\u0001ttps://track.example/x\"><tr><td>x</td></tr></table>",
            "<picture><source srcset=\"a.png 1x,\u0001https://track.example/x 2x\"><img src=\"DATA\"></picture>",
        ],
    )
    fun `a chapter read back as XML loads no web address`(html: String) = runTest {
        val chapter = firstChapter(html.replace("DATA", dataPng)).toByteArray()
        val elements = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(chapter)).getElementsByTagName("*")
        val loaded = (0 until elements.length).flatMap { at ->
            listOf("src", "srcset", "poster", "background", "style")
                .map { (elements.item(at) as Element).getAttribute(it) }
        }

        loaded.filter { "track.example" in it } shouldBe emptyList()
    }

    // A tag given the SVG namespace is a drawing to an XML parser, whose attributes load what they name
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        textBlock = """
        <g xmlns="http://www.w3.org/2000/svg" mask="url(https://track.example/x)">t</g> | t
        <rect xmlns="http://www.w3.org/2000/svg" clip-path="url(https://track.example/x)"></rect> | ``
        <use href="https://track.example/x#a"></use> | ``
        <p xmlns="http://www.w3.org/2000/svg" fill="url(https://track.example/x)">x</p> | <p>x</p>
        <p cursor="url(https://track.example/x),auto" data-src="https://track.example/x">x</p> | <p>x</p>
        <video src="data:application/vnd.apple.mpegurl;base64,AA">No video here</video> | ``
        <a href="https://example.com/a" ping="https://track.example/x">l</a> | <a href="https://example.com/a">l</a>
        <blockquote cite="https://track.example/x">q</blockquote> | <blockquote>q</blockquote>
        <p src="https://track.example/x" href="https://track.example/x">x</p> | <p>x</p>
        <my-line id="m">x <b>y</b></my-line> | <span id="m"></span>x <b>y</b>
        <p class="c" lang="ja" align="center">x<ruby>y<rt>z</rt></ruby></p> | <p class="c" lang="ja" align="center">x<ruby>y<rt>z</rt></ruby></p>
        <p hidden="">x</p><font color="red">y</font> | <p hidden="">x</p><font color="red">y</font>
        <aside epub:type="footnote x" role="doc-footnote">n</aside> | <aside epub:type="footnote" role="doc-footnote">n</aside>
        <a href="https://e.com/a" epub:type="noteref">1</a> | <a href="https://e.com/a" epub:type="noteref">1</a>
        <p epub:type="chapter" role="button">x</p> | <p>x</p>
        <i xml:lang="ja">x</i> | <i xml:lang="ja">x</i>""",
    )
    fun `a chapter keeps only the elements and attributes a book's text is made of`(
        html: String,
        kept: String,
    ) = runTest {
        firstChapter(html).substringAfter("</h2>").substringBefore("</section>") shouldBe kept
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        quoteCharacter = '`',
        textBlock = """
        color:RED !important;margin:0 -1.5em                      | color: RED !important; margin: 0 -1.5em
        font-family:'Noto Serif',"明朝",serif;font-size:80%       | font-family: 'Noto Serif',"明朝",serif; font-size: 80%
        width:calc((1px + 2em) * 3);color:rgb(1, 2, 3)            | width: calc((1px + 2em) * 3); color: rgb(1, 2, 3)
        text-indent:2em;/* a ; b */ text-align:center             | text-indent: 2em; text-align: center
        quotes:'Note: ' 'end';grid-area:a;color:#fff              | color: #fff
        background:1url(x);--a:U+0url(x);color:red                | color: red
        background:url(data:image/png;base64,AA);margin:0         | margin: 0
        --u:x;background:url(var(--u));color:var(--u)             | ``
        background:image-set(attr(title) 1x)                      | ``
        background:calc(url(x));background:xcalc(1px)             | ``
        color:r\65 d;font-family:'a(b'                            | ``
        text-align\3a u:x;font size:1px;text"x:1px;margin:0        | margin: 0""",
    )
    fun `a style keeps only text and box properties, whose values call nothing that loads`(
        style: String,
        kept: String,
    ) =
        runTest {
            Regex("style=\"([^\"]*)\"").find(firstChapter("<p style=\"${style.replace("\"", "&quot;")}\">x</p>"))
                ?.groupValues?.get(1)?.replace("&quot;", "\"").orEmpty() shouldBe kept
        }

    @Test
    fun `a local novel's chapter carries the pictures its book holds`() = runTest {
        val address = LocalNovelSource.pictureAddress("Saga", "Book.epub", "OEBPS/plate.png", 1)
        val chapter =
            chapter("Local", "l", { src -> LocalNovelPicture(png, "image/png").takeIf { src == address } }) {
                "<p>Text</p><img src=\"$address\">"
            }

        written(book = book.copy(chapters = listOf(chapter)))["OEBPS/images/image-1.png"]?.toList() shouldBe
            png.toList()
    }

    // An SVG can hold an address or a script, which a reader app would load or run
    @Test
    fun `an SVG picture is left out, the chapter's own and a local book's alike`() = runTest {
        val svg = LocalNovelPicture("<svg/>".toByteArray(), "image/svg+xml")
        val data = "data:image/svg+xml;base64," + Base64.getEncoder().encodeToString(svg.bytes)
        val chapter = chapter("Local", "l", { src -> svg.takeIf { src == "local" } }) {
            "<p>Text</p><img src=\"$data\"><img src=\"local\">"
        }

        val files = written(book = book.copy(chapters = listOf(chapter)))

        files.keys.filter { "images/image-" in it } shouldBe emptyList()
        files.chapter(0).toString(Charsets.UTF_8) shouldNotContain_ "<img"
    }

    // One such character anywhere, and a reader app refuses the file
    @Test
    fun `a character XML forbids is left out of every file, an emoji kept`() = runTest {
        val bad = "A\u0000\u000B\uFFFE\uD800B😀"
        val files = written(
            book = book.copy(
                title = bad,
                author = bad,
                artist = bad,
                description = bad,
                genres = listOf(bad),
                chapters = listOf(chapter(bad, "c") { "<p>$bad</p>" }),
            ),
        ).filterKeys { it.endsWith(".xhtml") || it.endsWith(".opf") || it.endsWith(".ncx") }
        val factory = DocumentBuilderFactory.newInstance()

        files.filterValues { runCatching { factory.newDocumentBuilder().parse(ByteArrayInputStream(it)) }.isFailure }
            .keys shouldBe emptySet()
        files.filterValues { "AB😀" !in it.toString(Charsets.UTF_8) }.keys shouldBe emptySet()
    }

    @Test
    fun `without pictures no picture file is written`() = runTest {
        written(EpubWriter(includePictures = false)).keys.filter { "images/" in it } shouldBe emptyList()
    }

    @Test
    fun `the book reads back through the local source's reader with its chapters`() = runTest {
        val files = written()
        val archive = EpubArchive { paths -> paths.mapNotNull { p -> files[p]?.let { p to it } }.toMap() }
        val parsed = EpubBook.parse(archive)

        EpubChapters.list(parsed, archive).map { it.title } shouldBe listOf("Chapter 1", "Chapter 2", "Chapter 3")
    }

    @Test
    fun `the read back book keeps its title, author and cover`() = runTest {
        val files = written()
        val parsed = EpubBook.parse { paths -> paths.mapNotNull { p -> files[p]?.let { p to it } }.toMap() }

        Triple(parsed.metadata.title, parsed.metadata.author, parsed.coverPath) shouldBe
            Triple("A & B", "Someone", "OEBPS/images/cover.png")
    }

    private suspend fun readBack(book: EpubExportBook): EpubBook {
        val out = ByteArrayOutputStream()
        EpubWriter().write(book, out)
        val files = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes() }
        }
        return EpubBook.parse { paths -> paths.mapNotNull { p -> files[p]?.let { p to it } }.toMap() }
    }

    @Test
    fun `a run's series position is written for EPUB 3 readers and for Calibre`() = runTest {
        val out = ByteArrayOutputStream()
        EpubWriter().write(book.copy(seriesPosition = 51), out)
        val opf = ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            val _ = generateSequence { zip.nextEntry }.first { it.name == "OEBPS/content.opf" }
            zip.readBytes().toString(Charsets.UTF_8)
        }

        listOf(
            """property="group-position">51<""" in opf,
            """name="calibre:series_index" content="51"""" in opf,
        ) shouldBe listOf(true, true)
    }

    @ParameterizedTest(name = "translated by {0}")
    @ValueSource(strings = ["DeepL + Google Translate", ""])
    fun `each engine known once the chapters are written is a translator, an original carrying none and no mark`(
        engines: String,
    ) = runTest {
        val translators = engines.split(" + ").filter(String::isNotEmpty)
        // As an export learns them: only from the chapter each translated
        val answered = mutableListOf<String>()
        val chapters = listOf(
            chapter("Chapter 1", "c1") {
                answered += translators
                "<p>One</p>"
            },
        )

        val opf = written(book = book.copy(chapters = chapters, translatedBy = { answered.toList() }))
            .getValue("OEBPS/content.opf").toString(Charsets.UTF_8)

        val named = Regex("""<dc:contributor id="([^"]+)">([^<]+)</dc:contributor>""").findAll(opf)
            .filter { """refines="#${it.groupValues[1]}" property="role" scheme="marc:relators">trl<""" in opf }
            .map { it.groupValues[2] }.toList()
        named shouldBe translators
        ("""<meta property="reikai:machine-translated">true</meta>""" in opf) shouldBe translators.isNotEmpty()
    }

    @Test
    fun `a whole novel's export carries no series position`() = runTest {
        readBack(book).metadata.seriesIndex shouldBe null
    }

    @Test
    fun `runs of one novel exported and imported read in their order`() = runTest {
        // Named so the file names alone would put the later run first.
        val volumes = listOf(
            "a.epub" to readBack(book.copy(seriesPosition = 51)),
            "b.epub" to readBack(book.copy(seriesPosition = 1)),
        )

        inVolumeOrder(volumes, { it.first }) { it.second.metadata.seriesIndex }.map { it.first } shouldBe
            listOf("b.epub", "a.epub")
    }

    @Test
    fun `a source's details survive an export and an import`() = runTest {
        val out = ByteArrayOutputStream()
        EpubWriter().write(
            book.copy(artist = "Drawer", status = "Ongoing", description = "First <it>.\n\nSecond\nline."),
            out,
        )
        val files = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes() }
        }
        val meta = EpubBook.parse { paths -> paths.mapNotNull { p -> files[p]?.let { p to it } }.toMap() }.metadata

        listOf(meta.artist, meta.status, meta.description, meta.genres) shouldBe
            listOf("Drawer", "Ongoing", "First <it>.\n\nSecond\nline.", listOf("Fantasy"))
    }

    // The local source hands over a book's text decoded, so storing it must not decode it again.
    @Test
    fun `a description that spells an entity keeps it through an export and an import`() = runTest {
        val out = ByteArrayOutputStream()
        EpubWriter().write(book.copy(description = "A &amp; B <tag>"), out)
        val files = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes() }
        }
        val meta = EpubBook.parse { paths -> paths.mapNotNull { p -> files[p]?.let { p to it } }.toMap() }.metadata

        SourceNovel(path = "p", name = meta.title, summary = meta.description).toNovel(LocalNovelSource.ID)
            .description shouldBe "A &amp; B <tag>"
    }

    @Test
    fun `a chapter keeps its text`() = runTest {
        written().chapter(0).toString(Charsets.UTF_8) shouldContain "One"
    }

    @Test
    fun `a chapter whose own heading names it gets no second heading`() = runTest {
        val nested = book.copy(
            chapters = listOf(
                chapter("I", "i") {
                    "<div><header><h2>I</h2></header><p>Text</p></div>"
                },
            ),
        )
        val out = ByteArrayOutputStream()
        EpubWriter().write(nested, out)
        val chapter = ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            val _ = generateSequence { zip.nextEntry }.first { it.name.startsWith("OEBPS/text/") }
            zip.readBytes().toString(Charsets.UTF_8)
        }

        Regex("<h2[^>]*>I</h2>").findAll(chapter).count() shouldBe 1
    }

    // IReader's source factory hands the chapter's name over as its first text, which arrives as a paragraph.
    @Test
    fun `a first paragraph that is the chapter's name becomes its one heading`() = runTest {
        val chapter = writtenChapter("Chapter 12: The Fight", "<p>Chapter 12 - The Fight</p><p>Kai ran.</p>")

        Regex("The Fight").findAll(chapter).count() shouldBe 2 // the <title> and the heading
        chapter shouldContain "<h2>Chapter 12 - The Fight</h2>"
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(
        strings = [
            "<p>Chapter 12 begins with rain.</p>",
            "<div>Foreword</div><p>Chapter 12</p>",
        ],
    )
    fun `a paragraph that is not the chapter opening on its name stays a paragraph under the heading`(html: String) =
        runTest {
            val chapter = writtenChapter("Chapter 12", html)

            chapter shouldContain "<h2>Chapter 12</h2>"
            chapter shouldContain html.substringAfter("</div>")
        }

    private suspend fun writtenChapter(title: String, html: String): String {
        val out = ByteArrayOutputStream()
        EpubWriter().write(book.copy(chapters = listOf(chapter(title, "c") { html })), out)
        return ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            val _ = generateSequence { zip.nextEntry }.first { it.name.startsWith("OEBPS/text/") }
            zip.readBytes().toString(Charsets.UTF_8)
        }
    }

    @Test
    fun `a script address and foreign markup do not survive`() = runTest {
        val scripted = book.copy(
            chapters = listOf(
                chapter("I", "i") {
                    "<p>Text</p><map><area href=\"javascript:alert(1)\"></map>" +
                        "<svg><set attributeName=\"href\" to=\"javascript:x\"/></svg>"
                },
            ),
        )
        val out = ByteArrayOutputStream()
        EpubWriter().write(scripted, out)
        val chapter = ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            val _ = generateSequence { zip.nextEntry }.first { it.name.startsWith("OEBPS/text/") }
            zip.readBytes().toString(Charsets.UTF_8)
        }

        listOf("javascript:", "<svg").filter { it in chapter } shouldBe emptyList()
    }

    private val linked =
        "<p><a href=\"#n\">to n</a></p><p><a href=\"#x\">to x</a></p><p><a href=\"#gone\">gone</a></p>" +
            "<p><a href=\"next.html\">next</a></p><p id=\"n\">N</p><p xml:id=\"x\">X</p>"

    private suspend fun firstChapter(html: String): String {
        val out = ByteArrayOutputStream()
        EpubWriter().write(book.copy(chapters = listOf(chapter("I", "i") { html })), out)
        return ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            val _ = generateSequence { zip.nextEntry }.first { it.name.startsWith("OEBPS/text/") }
            zip.readBytes().toString(Charsets.UTF_8)
        }
    }

    @Test
    fun `a jump to a place in the chapter stays a link and any other relative link keeps its text`() = runTest {
        Regex("href=\"(#[^\"]*|next[^\"]*)\"").findAll(firstChapter(linked)).map { it.groupValues[1] }.toList() shouldBe
            listOf("#n", "#x")
    }

    /** Both readers keep it, since a scheme's case does not matter to a web address. */
    @Test
    fun `a web link spelled in capitals stays a link`() = runTest {
        firstChapter("<p><a href=\"HTTPS://example.com/x\">l</a></p>") shouldContain "href=\"HTTPS://example.com/x\""
    }

    @Test
    fun `a target named by xml id gets the id its link names`() = runTest {
        firstChapter(linked) shouldContain "<p id=\"x\">X</p>"
    }

    /** Both readers follow a link to an old-style named anchor, so the book must too. */
    @Test
    fun `a target named by name gets the id its link names`() = runTest {
        val chapter = firstChapter("<p><a href=\"#fn1\">1</a></p><p><a name=\"fn1\">note</a></p>")

        listOf("href=\"#fn1\"", "id=\"fn1\"").filter { it !in chapter } shouldBe emptyList()
    }

    @Test
    fun `a target named by name that carries another id is linked by that id`() = runTest {
        firstChapter("<p><a href=\"#fn1\">1</a></p><p><a name=\"fn1\" id=\"note-1\">note</a></p>") shouldContain
            "href=\"#note-1\""
    }

    /** The target goes as a link to the source's site, and its id must outlive it. */
    @Test
    fun `a target that is itself a relative link keeps its id`() = runTest {
        firstChapter("<p><a href=\"#fn2\">2</a></p><p><a href=\"page2.html\" id=\"fn2\">note</a></p>") shouldContain
            "id=\"fn2\""
    }

    @Test
    fun `a target that is a dropped web picture keeps its id`() = runTest {
        firstChapter(
            "<p><a href=\"#pic\">see</a></p><p><img id=\"pic\" src=\"https://example.com/p.png\"/></p>",
        ) shouldContain
            "id=\"pic\""
    }

    @Test
    fun `a target that is a dropped control keeps its id`() = runTest {
        firstChapter("<p><a href=\"#back\">up</a></p><p><button id=\"back\">Back</button></p>") shouldContain
            "id=\"back\""
    }

    @Test
    fun `a percent-encoded jump to a place in the chapter stays a link`() = runTest {
        firstChapter("<p><a href=\"#note%20one\">1</a></p><p id=\"note one\">note</p>") shouldContain
            "href=\"#note%20one\""
    }

    /** An import joins a short chapter of any other book into the next, taking it for a part's title page. */
    @Test
    fun `a short chapter stays its own chapter through an export and an import`() = runTest {
        val out = ByteArrayOutputStream()
        val chapters =
            listOf(
                chapter("Note", "note") {
                    "<p>Thanks.</p>"
                },
                chapter("Chapter 1", "c1") { "<p>Text</p>" },
            )
        EpubWriter().write(book.copy(chapters = chapters), out)
        val files = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes() }
        }
        val archive = EpubArchive { paths -> paths.mapNotNull { p -> files[p]?.let { p to it } }.toMap() }

        EpubChapters.list(EpubBook.parse(archive), archive).map { it.title } shouldBe listOf("Note", "Chapter 1")
    }

    @Test
    fun `a cancelled export reads no chapter after the cancel`() = runTest {
        var read = 0
        val chapters = List(3) {
            chapter("C$it", "c$it") {
                read++
                "<p>x</p>"
            }
        }
        val job = Job()
        launch(job) { EpubWriter().write(book.copy(chapters = chapters), ByteArrayOutputStream()) { job.cancel() } }
        job.join()

        read shouldBe 1
    }

    /** A local chapter is keyed by its file, so a chapter's file must not move when earlier ones are left out. */
    @Test
    fun `a chapter keeps its file name when the chapters before it are not exported again`() = runTest {
        val (a, b, c) = book.chapters
        suspend fun fileOf(chapters: List<ExportChapter>, title: String): String {
            val files = LinkedHashMap<String, ByteArray>()
            val out = ByteArrayOutputStream()
            EpubWriter().write(book.copy(chapters = chapters), out)
            ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { zip ->
                generateSequence { zip.nextEntry }.forEach { files[it.name] = zip.readBytes() }
            }
            val archive = EpubArchive { paths -> paths.mapNotNull { p -> files[p]?.let { p to it } }.toMap() }
            return EpubChapters.list(EpubBook.parse(archive), archive).first { it.title == title }.key.path
        }

        fileOf(listOf(b, c), "Chapter 2") shouldBe fileOf(listOf(a, b, c), "Chapter 2")
    }

    @Test
    fun `two chapters sharing a source address get files of their own`() = runTest {
        val twins = List(2) { chapter("C$it", "same") { "<p>x</p>" } }

        written(book = book.copy(chapters = twins)).keys.count { it.startsWith("OEBPS/text/") } shouldBe 2
    }

    @Test
    fun `a picture typed image jpg is declared by its registered type`() {
        EpubWriter.decodeDataAddress("data:image/jpg;base64," + Base64.getEncoder().encodeToString(png))!!.mime shouldBe
            "image/jpeg"
    }

    /** A WebView reads a scheme in any case, so an export keeps what the reader shows. */
    @Test
    fun `a picture whose scheme is in capitals is still carried`() {
        EpubWriter.decodeDataAddress("DATA:image/png;base64," + Base64.getEncoder().encodeToString(png))!!.mime shouldBe
            "image/png"
    }

    /** The [index]th chapter's file, chapters being written in reading order. */
    private fun Map<String, ByteArray>.chapter(index: Int): ByteArray =
        filterKeys { it.startsWith("OEBPS/text/") }.values.elementAt(index)

    @IgnorableReturnValue
    private infix fun String.shouldNotContain_(text: String) = (text in this) shouldBe false
}
