package reikai.translate.page

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.GlossaryTerm
import reikai.translate.engine.LearnedName

class PageNamesTest {

    private fun learned(source: String) = GlossaryTerm(source, "$source in English", learned = true)

    private fun List<Pair<String, String>>.sources() = map { it.first }

    // Names Test Pages JA, KO and ZH, a murim chapter and a novel gave, and the lines a model handed back as names
    @ParameterizedTest(name = "{0}: {1}")
    @CsvSource(
        "花蓮縣政府, true",
        "陸軍花東防衛指揮部, true",
        "國軍C－130運輸機, true",
        "김민철, true",
        "마교의 정예들, true",
        "검은 달의 기사, true",
        "Lin Mo Yu, true",
        "'Mr. Smith, Jr.', true",
        "무신(武神), true",
        "シルフィエット・グレイラット, true",
        "アレクサンドロス, true",
        "ラノア王国魔法都市シャリーア, true",
        "北神カールマン三世アレクサンダー・ライバック, true",
        "カメヤマ カデミンタ, true",
        "コンスタンティノ, true",
        "アイウエオカキクケコ, true",
        "タダシ！, false",
        "오라버니?, false",
        "'オイ、タイ', false",
        "先生…, false",
        "'오빠, 언니', false",
        "アイウエオカキクケコサ, false",
        "モノラミンナダセ一トドナル, false",
        "ヒロマニフルエテギルヒ, false",
        "アレアレ オミサマ カデミンタ, false",
    )
    fun `a learned name that reads as a sentence or a misread line is not listed`(source: String, listed: Boolean) {
        val names = PageNames(listOf(learned(source)))

        names.ofPage.sources() shouldBe listOf(source).filter { listed }
        names.ofBox("$source x").sources() shouldBe listOf(source).filter { listed }
    }

    @Test
    fun `a box is told the learned names its first reading holds, and all the user's own`() {
        val names = PageNames(
            listOf(
                learned("花蓮"),
                learned("金田"),
                GlossaryTerm("相原", "Aihara"),
                GlossaryTerm("危ない！", "Look out!"),
                learned("藤原").copy(locked = true),
            ),
        )

        names.ofBox("花\n蓮 へ").sources() shouldBe listOf("花蓮", "相原", "危ない！", "藤原")
        names.ofBox("危ない！").sources() shouldBe listOf("危ない！", "相原", "藤原")
        names.ofBox("").sources() shouldBe listOf("相原", "危ない！", "藤原")
        names.ofPage.sources() shouldBe listOf("相原", "危ない！", "藤原", "花蓮", "金田")
    }

    @Test
    fun `a page is told the user's names first, then learned ones, up to a hundred, none too short to swap`() {
        val names = PageNames(
            (1..120).map { learned("学$it") } + GlossaryTerm("相原", "Aihara") + GlossaryTerm("A", "Short"),
        )

        names.ofPage.size shouldBe 100
        names.ofPage.sources().take(2) shouldBe listOf("相原", "学1")
        names.ofBox("学120").sources() shouldBe listOf("学1", "学12", "学120", "相原")
    }

    // A whole text of a page is a name where it is one word of a kind asked for, as a hero's name called out is
    @ParameterizedTest(name = "{0} ({1}) of a page reading {2}: {3}")
    @CsvSource(
        "이자하, character, 이자하!, true",
        "中華民國國防部, organisation, 中華民國國防部, true",
        "쓰르르, sfx, 쓰르르, false",
        "シブク マツダ, character, シブクマツダ, false",
        "シブク マツダ, character, シブク マツダ ガ, true",
        "교주, title, 교주님 오셨다, true",
        "タダシ！, character, タダシ！ ドコダ, false",
    )
    fun `a page's name is learned unless it reads as a passage or is a balloon handed back`(
        source: String,
        kind: String,
        text: String,
        learned: Boolean,
    ) {
        PageNames.isLearnable(LearnedName(source, "x", kind), listOf("…", text)) shouldBe learned
    }
}
