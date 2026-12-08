package reikai.presentation.reader.text

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.presentation.reader.text.NovelWindowDiff.Step

class NovelWindowDiffTest {

    @Test
    fun `an open grows the window below the chapter before above it`() {
        NovelWindowDiff.plan(rendered = listOf(2L), wanted = listOf(1L, 2L, 3L)) shouldBe
            listOf(Step.Append(3L), Step.Prepend(1L))
    }

    @Test
    fun `chapters above arrive nearest first`() {
        NovelWindowDiff.plan(rendered = listOf(3L), wanted = listOf(1L, 2L, 3L)) shouldBe
            listOf(Step.Prepend(2L), Step.Prepend(1L))
    }

    @Test
    fun `a forward crossing drops the chapter behind before adding the one ahead`() {
        NovelWindowDiff.plan(rendered = listOf(1L, 2L, 3L), wanted = listOf(2L, 3L, 4L)) shouldBe
            listOf(Step.Evict(1L), Step.Append(4L))
    }

    @Test
    fun `a window that already matches needs nothing`() {
        NovelWindowDiff.plan(rendered = listOf(1L, 2L), wanted = listOf(1L, 2L)) shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("changes")
    fun `a changed chapter is drawn again from the window's edge, never the one being read`(
        case: String,
        changed: Set<Long>,
        steps: List<Step>,
    ) {
        NovelWindowDiff.plan(
            rendered = listOf(1L, 2L, 3L, 4L),
            wanted = listOf(1L, 2L, 3L, 4L),
            anchor = 2L,
            changed = changed,
        ) shouldBe steps
    }

    companion object {
        @JvmStatic
        fun changes() = listOf(
            Arguments.of(
                "one below, with the one after it",
                setOf(3L),
                listOf(Step.Evict(3L), Step.Evict(4L), Step.Append(3L), Step.Append(4L)),
            ),
            Arguments.of("one above", setOf(1L), listOf(Step.Evict(1L), Step.Prepend(1L))),
            Arguments.of("the one being read", setOf(2L), emptyList<Step>()),
        )
    }
}
