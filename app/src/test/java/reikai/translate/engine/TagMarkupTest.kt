package reikai.translate.engine

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class TagMarkupTest {

    /** The whole rule: what an answer is judged as beside its unit, or that it is refused. */
    @ParameterizedTest(name = "{0} answered {1}")
    @CsvSource(
        delimiter = '|',
        nullValues = ["refused"],
        textBlock = """
            그는 떠났다. | He left. | He left.
# not the unit's, opened and closed: off in any spelling
            그는 떠났다. | <b1>He</b1> <i2>left</i2>. | He left.
            그는 | <b1>He</b> | He
            그는 | <B1>He</b1> | He
            그는 | <b1 class="x">He</b1> | He
            그는 | <b>He</b> | He
            그는 | <b>He</i> left</b> | refused
            <b1>그는</b1> 떠났다. | <b2>He</b2> left. | He left.
            <b1>그는</b1> 떠났다. | <b1>He</b1> <i2>left</i2>. | <b1>He</b1> left.
            <b1>그는</b1> 떠났다. | <b1>He</b1> <b2>left</b2>. | <b1>He</b1> left.
            <b1>【레벨】</b1> 상승 | <b>[Level]</b> up | [Level] up
            <b1>【레벨】</b1> 상승 | <B1>[Level]</B1> up | [Level] up
# the unit's own stay, to be checked
            <b1>그는</b1> 떠났다. | <b1>He</b1> <b1>left</b1>. | <b1>He</b1> <b1>left</b1>.
# opened or closed alone: refused
            그는 떠났다. | <b1>He left. | refused
            그는 떠났다. | He left.</b1> | refused
            그는 떠났다. | He<b1/> left. | refused
            <b1>그는</b1> 떠났다. | <b1>He</b> left. | refused
            그는 <b1>검</b1>을 | He took <b>the sword. | refused
            그는 검을 | He took <b>the sword. | refused
            S1 단계 시작 | <s1> stage starts | refused
            〈마크〉 등장 | <mark> appears | refused
# brackets in the unit change nothing but the very name they hold
            【레벨업】 | <b1>[Level up]</b1> | [Level up]
            <b1>[레벨]</b1> 상승 | <b1>[Level]</b1> <i2>up</i2> | <b1>[Level]</b1> up
            【B】랭크 | <b>[B] rank</b> | [B] rank
            〈s1〉 단계 시작 | <s1> stage starts | <s1> stage starts
            〈s1〉 단계 시작 | <b2><s1> stage</b2> starts | <s1> stage starts
            ＜a1＞ 시작 | <a1> starts | <a1> starts
            <A1> 시작 | <A1> starts | <A1> starts
            【B】랭크 | <B> rank | <B> rank
            《s1》 끝 《/s1》 | <s1> end </s1> | <s1> end </s1>
            <${TagMarkup.WORD_JOINER}b1>태그 | the <b1> tag | the <b1> tag
# markup the unit's own words spell stays, and no word is lost to a tag of its name
            <a href="x">여기</a>를 누르세요 | Click <a href="x">here</a> | Click <a href="x">here</a>
            <span style="font-weight: 400;">그는</span> | <span style="font-weight: 400;">He</span> | <span style="font-weight: 400;">He</span>
            <a href="x">여기</a> | <b1><a href="x">here</a></b1> | <a href="x">here</a>
            〈S〉급 헌터 | <S>-rank <s>hunter</s> | refused
            〈S〉급 〈S〉 | <S>-rank [S] <s>hunter</s> | refused
            〈s1〉 단계 시작 | <s1> stage <s2>starts</s2> | <s1> stage starts
            【B】랭크 | <B>rank</b> | refused
# no formatting tag
            레벨5 달성 | <level5>reached</level5> | <level5>reached</level5>
            시스템 | <System> on | <System> on
            하트 | I <3 you | I <3 you
            표정 | >_< | >_<
            식 | x < b | x < b
# spacing as the model wrote it, but for a doubled space
            그는 떠났다. | He <b1> left </b1>. | He left .
            그는 떠났다. | <b1>He </b1> left | He left
            그는 떠났다. | <b1>One</b1><i2>Two</i2> | OneTwo
            그는 떠났다. | un<b1>believ</b1><i2>able</i2> | unbelievable
            그는 떠났다. | <b1>Quoi </b1>! | Quoi !
            그는 떠났다. | '<b1>He</b1>

<b1>left</b1>' | 'He

left'""",
    )
    fun `an answer loses the tags that are not its line's, or is refused`(
        unit: String,
        answer: String,
        judged: String?,
    ) {
        TagMarkup.cleaned(unit, answer) shouldBe judged
    }
}
