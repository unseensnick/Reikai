package reikai.translate

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.jsoup.Jsoup
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import java.util.Locale

class TranslationSegmentsTest {

    private fun segments(markup: String) = TranslationSegments.ofHtml(markup, Locale.KOREAN)

    /** The rebuilt chapter with its source marks unwrapped, for the cases about structure. */
    private fun html(
        markup: String,
        vararg pairs: Pair<String, String>,
    ) = unmarked(segments(markup).rebuild(mapOf(*pairs), "en").html)

    private fun unmarked(html: String): String {
        val body = Jsoup.parseBodyFragment(html).apply { outputSettings().prettyPrint(false) }.body()
        body.select("span[${TranslationSegments.SOURCE_ATTR}]").unwrap()
        return body.html()
    }

    // Never sent, so its marks are changed where it is shown, and only among lines that read translated
    @ParameterizedTest(name = "{0} into {2}: {3}")
    @CsvSource(
        delimiter = '|',
        value = [
            "<p>「行く」</p><p>「……」</p> | “Go” | en | <p>“Go”</p><p>“……”</p>",
            "<p>「行く」</p><p>　<i>『！？』</i> </p> | “Go” | en | <p>“Go”</p><p>　<i>“！？”</i> </p>",
            "<p>「行く」</p><p>「……<br>……」</p> | “Go” | en | <p>“Go”</p><p>“……<br>……”</p>",
            "<p>「行く」</p><p>……</p><p>***</p> | “Go” | en | <p>“Go”</p><p>……</p><p>***</p>",
            // Only its own marks change, and one holding nothing else stays
            "<p>「行く」</p><p>「『……』」</p><p>「『』」</p> | “Go” | en | <p>“Go”</p><p>“『……』”</p><p>「『』」</p>",
            // Its marks round a footnote or a tag's edge are in no one text
            "<p>「行く」</p><p>「……<i>！</i>」</p> | “Go” | en | <p>“Go”</p><p>「……<i>！</i>」</p>",
            "<p>「行く」</p><p>「……」</p> | 「行こう」 | ja | <p>「行こう」</p><p>「……」</p>",
            // Most of it still the original, and nothing of it translated
            "<p>「行く」</p><p>もう帰る時間だよ</p><p>「……」</p> | “Go” | en | <p>“Go”</p><p>もう帰る時間だよ</p><p>「……」</p>",
            "<p>「行く」</p><p>「……」</p> | 「行く」 | en | <p>「行く」</p><p>「……」</p>",
        ],
    )
    fun `speech with no word in it takes the reading language's marks in a chapter mostly translated`(
        chapter: String,
        answer: String,
        to: String,
        shown: String,
    ) {
        val rebuilt = TranslationSegments.ofHtml(chapter, Locale.JAPANESE).rebuild(mapOf("「行く」" to answer), to)

        unmarked(rebuilt.html) shouldBe shown
    }

    @ParameterizedTest(name = "answered {0}: {1}")
    @CsvSource(
        "行く=Go, true",
        "行く=行く, false",
        "「っ！」=「！」, false",
        "「っ！」=“Gah!”, true",
        "other=Other, false",
    )
    fun `a chapter has a translation only where a line reads in other words`(answer: String, has: Boolean) {
        val (line, words) = answer.split('=')

        TranslationSegments.ofHtml("<p>行く</p><p>「っ！」</p><p>帰る</p>", Locale.JAPANESE)
            .rebuild(mapOf(line to words), "en").hasTranslation shouldBe has
    }

    // Another chapter's stock line says nothing of whether this one was begun
    @ParameterizedTest(name = "{0} of 100 characters answered as {1}: {2}")
    @CsvSource("9, Yes, true", "10, Yes, false", "50, Yes, false", "50, same, true")
    fun `a chapter is barely translated while under a tenth of it reads in other words`(
        length: Int,
        answer: String,
        barely: Boolean,
    ) {
        val line = "は".repeat(length)
        val chapter = TranslationSegments.ofHtml("<p>$line</p><p>${"い".repeat(100 - length)}</p>", Locale.JAPANESE)

        chapter.rebuild(mapOf(line to if (answer == "same") line else answer), "en").isBarely shouldBe barely
    }

    @ParameterizedTest(name = "barely {0}")
    @ValueSource(booleans = [true, false])
    fun `a folder that cannot be read is told however much of the chapter shows translated`(barely: Boolean) {
        val shown = TranslationPlanning.FOLDER_UNREADABLE.copy(mostlyIn = "en", partly = true, barely = barely)

        TranslationPlanning.isFolderUnreadable(shown) shouldBe true
    }

    @Test
    fun `each paragraph is one segment, put back in its place`() {
        html("<p>가</p><p>나</p>", "가" to "A", "나" to "B") shouldBe "<p>A</p><p>B</p>"
    }

    @Test
    fun `formatting inside a sentence is sent as numbered tags`() {
        segments("<p>그는 <b>검</b>을 <i>조용히</i> 들었다.</p>").texts shouldBe listOf("그는 <b1>검</b1>을 <i2>조용히</i2> 들었다.")
    }

    @Test
    fun `a span is sent as a tag only where it is styled`() {
        segments("<p>그는 <span>검</span>을 <span style=\"color:red\">들었다</span>.</p>").texts shouldBe
            listOf("그는 검을 <span1>들었다</span1>.")
    }

    @Test
    fun `an answer's tags come back as the elements they stand for`() {
        html("<p>그는 <b>검</b>을 들었다.</p>", "그는 <b1>검</b1>을 들었다." to "He took <b1>the sword</b1>.") shouldBe
            "<p>He took <b>the sword</b>.</p>"
    }

    @Test
    fun `a tag written as text in the chapter comes back as text`() {
        val segments = segments("<p>&lt;b1&gt;굵게&lt;/b1&gt; 쓴다.</p>")
        val unit = segments.texts.single()

        unmarked(segments.rebuild(mapOf(unit to unit.replace("굵게", "bold").replace("쓴다", "writes")), "en").html)
            .filter { it.code != 0x2060 } shouldBe "<p>&lt;b1&gt;bold&lt;/b1&gt; writes.</p>"
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "   "])
    fun `a blank answer to words is not taken`(answer: String) {
        TranslationSegments.accepts("그는 떠났다.", answer) shouldBe false
    }

    // One rule decides whether an answer is usable, for the writer, the read-back, the rebuild and the finished check
    @ParameterizedTest(name = "{0} answered {1}: usable {2}")
    @CsvSource(
        delimiter = '|',
        value = [
            "<b1>그는</b1> 떠났다. | <b1>He</b1> left. | true",
            "<b1>그는</b1> 떠났다. | <b1></b1> | false",
            "<b1>그는</b1> 떠났다. | '' | false",
            "그는 떠났다. | He left. | true",
            "그는 떠났다. | '  ' | false",
            "…… | …… | true",
            "…… | '' | true",
        ],
    )
    fun `an answer is usable when it has text past its tags, its tags matched`(
        unit: String,
        answer: String,
        usable: Boolean,
    ) {
        TranslationSegments.accepts(unit, answer) shouldBe usable
    }

    @Test
    fun `a run whose plain answer came back blank keeps its original`() {
        html("<p>그는 <b>검</b>을 들었다.</p>", "그는 검을 들었다." to "  ") shouldBe "<p>그는 <b>검</b>을 들었다.</p>"
    }

    @Test
    fun `a link keeps its address`() {
        html("<p><a href=\"/x\" class=\"n\">여기</a>를 봐라.</p>", "<a1>여기</a1>를 봐라." to "Look <a1>here</a1>.") shouldBe
            "<p>Look <a href=\"/x\" class=\"n\">here</a>.</p>"
    }

    @Test
    fun `nested formatting keeps its nesting`() {
        val unit = "<i1>정말 <b2>바보</b2></i1>다."

        segments("<p><i>정말 <b>바보</b></i>다.</p>").texts shouldBe listOf(unit)
        html("<p><i>정말 <b>바보</b></i>다.</p>", unit to "<i1>truly a <b2>fool</b2></i1>.") shouldBe
            "<p><i>truly a <b>fool</b></i>.</p>"
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(
        "a tag left out, He took the sword.",
        "a tag doubled, <i2>He</i2> <b1>took</b1> <b1>the sword</b1>.",
        "a tag left open, <i2>He</i2> took <b1>the sword.",
        "misnested tags, <i2>He <b1>took</i2> the sword</b1>.",
        "a tag renumbered, He took <b3>the sword</b3>.",
    )
    fun `an answer whose tags do not match is not accepted`(case: String, answer: String) {
        TranslationSegments.accepts("<i2>그는</i2> <b1>검</b1>을 들었다.", answer) shouldBe false
    }

    @Test
    fun `an answer with every tag closed and nested is accepted`() {
        TranslationSegments.accepts("<i1>그는 <b2>검</b2></i1>.", "<i1>He took <b2>the sword</b2></i1>.") shouldBe true
    }

    @Test
    fun `a unit whose tags did not come back is sent plain and run by run`() {
        TranslationSegments.fallbackTexts("<i1>정말 <b2>바보</b2></i1>다.") shouldBe listOf("정말 바보다.", "정말 바보", "바보")
    }

    @Test
    fun `without its tags, a run found once in the sentence is wrapped there, case and punctuation aside`() {
        html(
            "<p>그는 <b>검</b>을 들었다.</p>",
            "그는 검을 들었다." to "He took the Sword.",
            "검" to "\"sword\"",
        ) shouldBe "<p>He took the <b>Sword</b>.</p>"
    }

    @Test
    fun `without its tags, a run found twice loses its formatting and keeps its words`() {
        html("<p>그는 <b>검</b>을 들었다.</p>", "그는 검을 들었다." to "The sword met a sword.", "검" to "sword") shouldBe
            "<p>The sword met a sword.</p>"
    }

    @Test
    fun `without its tags, a run is matched only at word edges in a spaced language`() {
        html("<p><b>예술</b>을 시작했다.</p>", "예술을 시작했다." to "He started art.", "예술" to "art") shouldBe
            "<p>He started <b>art</b>.</p>"
    }

    @Test
    fun `without its tags, a nested run must fall inside its parent's match`() {
        html(
            "<p><i>정말 <b>바보</b></i>다. 바보.</p>",
            "정말 바보다. 바보." to "Truly a dummy. Fool.",
            "정말 바보" to "Truly a dummy",
            "바보" to "fool",
        ) shouldBe "<p><i>Truly a dummy</i>. Fool.</p>"
    }

    @Test
    fun `each translated stretch is marked with the index of its original`() {
        val rebuilt = segments("<p>가</p><p>나</p>").rebuild(mapOf("가" to "A", "나" to "B"), "en")

        (rebuilt.html to rebuilt.originals) shouldBe (
            "<p><span data-rk-src=\"0\">A</span></p><p><span data-rk-src=\"1\">B</span></p>" to listOf("가", "나")
            )
    }

    @Test
    fun `a stretch left untranslated carries no mark`() {
        segments("<p>가</p><p>나</p>").rebuild(mapOf("가" to "A"), "en").html shouldBe
            "<p><span data-rk-src=\"0\">A</span></p><p>나</p>"
    }

    // As a line in a foreign script, a symbol run or a paragraph already in the reading language comes back; one
    // word split in two is an improvement, not the same words
    @ParameterizedTest(name = "{0} answered {2}: left {3}")
    @CsvSource(
        "<i>a b</i>, a b, a b, true",
        "a b, a b, ' a \u00a0b\n', true",
        "a  b, a b, a b, true",
        "a <b>b</b> c, a <b1>b</b1> c, a <b1>b</b1>  c, true",
        "a <b>b</b> c, a b c, a b  c, true",
        "a <b>b</b> c, a <b1>b</b1> c, a c <b1>b</b1>, false",
        "alot, alot, a lot, false",
    )
    fun `a stretch answered with its own words is left as it was, with no mark and no original`(
        original: String,
        asked: String,
        answer: String,
        left: Boolean,
    ) {
        val rebuilt = segments("<p>$original</p><p>나</p>").rebuild(mapOf(asked to answer, "나" to "B"), "en")

        rebuilt.html.startsWith("<p>$original</p>") shouldBe left
        rebuilt.originals.size shouldBe if (left) 1 else 2
        rebuilt.isMostlyTranslated shouldBe true
    }

    // A script with no spaces joins its pieces with none, which is no change of words either
    @Test
    fun `a long stretch whose every piece comes back is left as it was in an unspaced language`() {
        val long = "One sentence. ".repeat(100).trim()
        val chapter = segments("<p>$long</p>")

        val rebuilt = chapter.rebuild(chapter.texts.associateWith { "$it " }, "ja")

        (chapter.texts.size > 1) shouldBe true
        (rebuilt.html to rebuilt.originals) shouldBe ("<p>$long</p>" to emptyList<String>())
    }

    // A chapter with no tags of its own is cut into paragraphs at blank lines, which would leave half with no original
    @ParameterizedTest(name = "asked {0}")
    @CsvSource("with its tags", "plain")
    fun `a blank line inside an answer does not cut its stretch`(asked: String) {
        val answer = if (asked == "plain") "가 나" to "A\n \nB" else "<b1>가</b1> 나" to "<b1>A</b1>\n\nB"

        segments("<b>가</b> 나").rebuild(mapOf(answer), "en").html shouldNotContain "\n"
    }

    @ParameterizedTest(name = "{0} answered of three equal paragraphs: {1}")
    @CsvSource("가;나;다, true", "가;나, true", "가, false", "'', false")
    fun `a chapter is mostly translated while under half its text is left as it was`(
        answered: String,
        mostly: Boolean,
    ) {
        val answers = answered.split(";").associateWith { "A" }

        segments("<p>가</p><p>나</p><p>다</p><p>***</p>").rebuild(answers, "en").isMostlyTranslated shouldBe mostly
    }

    @Test
    fun `a paragraph wrapped whole in one element keeps it, not sent as a tag`() {
        (segments("<p><i>속삭임</i></p>").texts to html("<p><i>속삭임</i></p>", "속삭임" to "Whisper")) shouldBe
            (listOf("속삭임") to "<p><i>Whisper</i></p>")
    }

    @Test
    fun `a footnote mark is kept out of the sentence and after it`() {
        html("<p>그가 말했다<sup>1</sup> 비가 왔다.</p>", "그가 말했다 비가 왔다." to "He said it rained.") shouldBe
            "<p>He said it rained.<sup>1</sup></p>"
    }

    @Test
    fun `a footnote mark inside formatting is kept, not sent`() {
        html("<p>그가 <b>말했다<sup>2</sup></b>.</p>", "그가 <b1>말했다</b1>." to "He <b1>said</b1>.") shouldBe
            "<p>He <b>said</b>.<sup>2</sup></p>"
    }

    @Test
    fun `a footnote mark inside a whole-paragraph wrapper is kept inside it`() {
        html("<p><i>속삭임<sup>3</sup></i></p>", "속삭임" to "Whisper") shouldBe "<p><i>Whisper<sup>3</sup></i></p>"
    }

    @Test
    fun `ruby readings are never sent and leave with their base text`() {
        val chapter = "<p><ruby>漢<rp>(</rp><rt>かん</rt><rp>)</rp>字<rt>じ</rt></ruby>を読む。</p>"

        unmarked(
            TranslationSegments.ofHtml(chapter, Locale.JAPANESE).rebuild(mapOf("漢字を読む。" to "Read kanji."), "en").html,
        ) shouldBe
            "<p>Read kanji.</p>"
    }

    @Test
    fun `one newline inside a paragraph is a space, not a cut`() {
        segments("<p>그는\n떠났다.</p>").texts shouldBe listOf("그는 떠났다.")
    }

    @Test
    fun `a comment inside a sentence does not cut it`() {
        segments("<p>그는 <!-- x -->떠났다.</p>").texts shouldBe listOf("그는 떠났다.")
    }

    @Test
    fun `lines split by a break are separate segments`() {
        html("가<br>나", "가" to "A", "나" to "B") shouldBe "A<br>B"
    }

    @Test
    fun `a break inside formatting still splits the lines`() {
        segments("<p><span>가<br>나</span></p>").texts shouldBe listOf("가", "나")
    }

    @Test
    fun `a picture inside a paragraph stays between its two halves`() {
        html("<p>가<img src=\"x\">나</p>", "가" to "A", "나" to "B") shouldBe "<p>A<img src=\"x\">B</p>"
    }

    @Test
    fun `blank-line paragraphs of a chapter with no tags are separate segments`() {
        html("가\n\n나", "가" to "A", "나" to "B") shouldBe "A\n\nB"
    }

    @Test
    fun `a plain-text chapter's HTML form translates paragraph by paragraph, escaped`() {
        html("<div data-reikai-plain-text=\"1\"><p>가 &lt; 나</p><p>다</p></div>", "가 < 나" to "A < B", "다" to "C") shouldBe
            "<div data-reikai-plain-text=\"1\"><p>A &lt; B</p><p>C</p></div>"
    }

    @Test
    fun `a nested block is cut at its own edges`() {
        html("<div>가<p>나</p>다</div>", "가" to "A", "나" to "B", "다" to "C") shouldBe "<div>A<p>B</p>C</div>"
    }

    @Test
    fun `preformatted text and styles are never sent`() {
        segments("<p>가</p><pre>코드</pre><style>p{}</style>").texts shouldBe listOf("가")
    }

    @Test
    fun `text with no letters is never sent`() {
        segments("<p>***</p><p>12</p>").texts.shouldBeEmpty()
    }

    @Test
    fun `a repeated paragraph is sent once and put back at both`() {
        val s = segments("<p>가</p><p>가</p>")

        (s.texts to unmarked(s.rebuild(mapOf("가" to "A"), "en").html)) shouldBe (listOf("가") to "<p>A</p><p>A</p>")
    }

    @Test
    fun `a text left untranslated keeps its original`() {
        html("<p>가</p><p>나</p>", "가" to "A") shouldBe "<p>A</p><p>나</p>"
    }

    @Test
    fun `a translation's markup characters come back escaped`() {
        html("<p>가 &amp; 나</p>", "가 & 나" to "A < B & C") shouldBe "<p>A &lt; B &amp; C</p>"
    }

    @Test
    fun `a wall of text is sent in sentence groups no longer than the cap`() {
        val wall = (1..200).joinToString(" ") { "그는 산길을 따라 $it 걸었다." }

        segments("<p>$wall</p>").texts.filter { it.length > TranslationSegments.MAX_PIECE }.shouldBeEmpty()
    }

    @Test
    fun `a wall is never cut inside a formatted run`() {
        val inside = (1..60).joinToString(" ") { "그는 $it 걸었다." }
        val wall =
            (1..60).joinToString(" ") { "가나다 $it." } + " <b>$inside</b> " + (1..60).joinToString(" ") { "라마 $it." }

        segments("<p>$wall</p>").texts.count { "<b1>" in it && "</b1>" in it } shouldBe 1
    }

    @Test
    fun `a wall's groups come back joined by a space for a spaced language`() {
        val wall = (1..400).joinToString(" ") { "가나다 $it." }
        val s = segments("<p>$wall</p>")

        unmarked(s.rebuild(s.texts.associateWith { "X" }, "en").html) shouldBe
            "<p>${List(s.texts.size) { "X" }.joinToString(" ")}</p>"
    }

    @Test
    fun `a wall's groups come back joined directly for Japanese`() {
        val wall = (1..200).joinToString(" ") { "He walked $it." }
        val s = TranslationSegments.ofHtml("<p>$wall</p>", Locale.ENGLISH)

        unmarked(s.rebuild(s.texts.associateWith { "歩いた。" }, "ja").html) shouldBe
            "<p>${"歩いた。".repeat(s.texts.size)}</p>"
    }

    @Test
    fun `a wall with one group missing keeps its original whole`() {
        val wall = (1..400).joinToString(" ") { "가나다 $it." }
        val s = segments("<p>$wall</p>")

        unmarked(s.rebuild(mapOf(s.texts.first() to "X"), "en").html) shouldBe "<p>$wall</p>"
    }
}
