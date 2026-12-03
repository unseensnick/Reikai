package reikai.domain.reader

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.source.SourceKey

/**
 * The rule both readers write through: the source of the entry that owns a chapter decides whether
 * writing it stays private, so one session over a merged series can hold both answers.
 */
class ChapterIncognitoTest {

    /** Owner 1 is on [private], owner 2 on [public], owner 3 on [private] as well. */
    class Sources(private val name: String, val private: SourceKey, val public: SourceKey) {
        override fun toString() = name

        val ownerSource = mapOf(1L to private, 2L to public, 3L to private)
    }

    private fun incognito(sources: Sources, asked: MutableList<SourceKey?> = mutableListOf()) = ChapterIncognito(
        privateAtStart = false,
        sourceOf = { sources.ownerSource[it] },
        isIncognito = { source ->
            asked += source
            source == sources.private
        },
    )

    @ParameterizedTest(name = "{0}")
    @MethodSource("sources")
    fun `each chapter is private by its own owner's source`(sources: Sources) = runTest {
        val incognito = incognito(sources)

        listOf(incognito.of(1L), incognito.of(2L)) shouldBe listOf(true, false)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("sources")
    fun `a source is asked once however many of its chapters are written`(sources: Sources) = runTest {
        val asked = mutableListOf<SourceKey?>()
        val incognito = incognito(sources, asked)

        val _ = incognito.of(1L)
        val _ = incognito.of(3L)
        val _ = incognito.of(1L)

        asked shouldBe listOf(sources.private)
    }

    /** A novel whose row cannot be read has no source to ask, so the global setting answers for it. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("sources")
    fun `an owner with no source falls back to the global answer`(sources: Sources) = runTest {
        val incognito = ChapterIncognito(
            privateAtStart = false,
            sourceOf = { sources.ownerSource[it] },
            isIncognito = { it == null },
        )

        incognito.of(99L) shouldBe true
    }

    /** A relaunch turns the global switch off behind the user; a session begun in it stays private. */
    @Test
    fun `a session begun in incognito stays private after the switch turns off`() = runTest {
        val incognito = ChapterIncognito(privateAtStart = true, sourceOf = { null }, isIncognito = { false })

        incognito.of(1L) shouldBe true
    }

    companion object {
        @JvmStatic
        fun sources() = listOf(
            Sources("manga", SourceKey.Manga(10L), SourceKey.Manga(20L)),
            Sources("novel", SourceKey.Novel("alpha"), SourceKey.Novel("beta")),
        )
    }
}
