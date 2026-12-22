package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.PaidRequests
import reikai.translate.TranslationStorage
import reikai.translate.engine.AiEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult

class ImageAnswersTest {

    private class Cache : TranslationCacheRepository {
        val rows = mutableMapOf<String, String>()
        override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
        override suspend fun put(entries: Map<String, String>) = rows.putAll(entries)
        override suspend fun clear() = rows.clear()
    }

    private val storage = TranslationStorage(Cache(), mockk(relaxed = true))
    private val asked = mutableListOf<String>()

    private suspend fun ImageAnswers.ask(prompt: String) = of(ByteArray(1), prompt, { it }) {
        "answer ${asked.size}".also {
            asked +=
                prompt
        }
    }

    @Test
    fun `a run after a failure is answered what the engine already answered, without asking it`() = runTest {
        val _ = ImageAnswers(storage.session(), "reader", PaidRequests(), null, { true }) { true }.ask("whole page")

        val replayed = ImageAnswers(storage.session(), "reader", PaidRequests(), null, {
            true
        }) { true }.ask("whole page")

        (replayed to asked) shouldBe ("answer 0" to listOf("whole page"))
    }

    // A kept answer belongs to one picture under one reader's settings, or another page would be answered this one's
    @ParameterizedTest(name = "{0}: asked {3}")
    @CsvSource(
        "the same picture and reader, 1, reader, 1",
        "another picture, 2, reader, 2",
        "another reader's settings, 1, other reader, 2",
    )
    fun `a kept answer is replayed only for the same picture under the same reader`(
        case: String,
        image: Byte,
        readKey: String,
        times: Int,
    ) = runTest {
        val answers = { key: String -> ImageAnswers(storage.session(), key, PaidRequests(), null, { true }) { true } }
        val _ = answers("reader").of(byteArrayOf(1), "whole page", { it }) { "first".also { asked += "1" } }

        val _ = answers(readKey).of(byteArrayOf(image), "whole page", { it }) {
            "second".also { asked += "2" }
        }

        asked.size shouldBe times
    }

    // The reader's model switched while a question was out: its answer is the other model's, so a later run asks again
    @ParameterizedTest(name = "settings unchanged {0}: asked {1}")
    @CsvSource("true, 1", "false, 2")
    fun `an answer given as the reader's settings changed is not kept for a later run`(unchanged: Boolean, times: Int) =
        runTest {
            val _ = ImageAnswers(storage.session(), "reader", PaidRequests(), null, {
                unchanged
            }) { true }.ask("whole page")

            val _ = ImageAnswers(storage.session(), "reader", PaidRequests(), null, { true }) { true }.ask("whole page")

            asked.size shouldBe times
        }

    @Test
    fun `an answer a question cannot use, kept before it judged its answers, is asked again rather than replayed`() =
        runTest {
            val _ = ImageAnswers(storage.session(), "reader", PaidRequests(), null, {
                true
            }) { true }.of(ByteArray(1), "re-read", {
                it
            }) { "" }

            val again = ImageAnswers(storage.session(), "reader", PaidRequests(), null, {
                true
            }) { true }.of(ByteArray(1), "re-read", {
                it.takeIf(String::isNotBlank)
            }) {
                "You"
            }

            again shouldBe "You"
        }

    // A name learned on an earlier page, or one the user set since, changes the names a question lists, not the question
    @Test
    fun `a question asked again with other names listed is answered what was already paid for`() = runTest {
        val _ = ImageAnswers(storage.session(), "reader", PaidRequests(), null, {
            true
        }) { true }.ask("whole page" + AiEngine.NAMES)

        val replayed = ImageAnswers(storage.session(), "reader", PaidRequests(), null, { true }) { true }
            .ask("whole page" + AiEngine.spellings(listOf("상원" to "Sangwon")) + AiEngine.NAMES)

        (replayed to asked.size) shouldBe ("answer 0" to 1)
    }

    // The first answer is "answer 0"; one that was usable is kept and answers again from the cache, unpaid; one that was
    // not goes out again to a free engine, never to one that charges, which gets this run's answer read as the first was
    @ParameterizedTest(name = "may ask again {0}, first answer usable {1}: second {2}, asked {3}")
    @CsvSource(
        "true, true, answer 0, 1",
        "true, false, answer 1, 2",
        "false, true, answer 0, 1",
        "false, false, nothing, 1",
    )
    fun `a question asked again in one run goes out again only to an engine that charges nothing`(
        mayAskAgain: Boolean,
        firstUsable: Boolean,
        second: String,
        askedTimes: Int,
    ) = runTest {
        val answers = ImageAnswers(storage.session(), "reader", PaidRequests(), null, { true }) { mayAskAgain }
        val usable = { answer: String -> answer.takeIf { firstUsable || it != "answer 0" } }
        val ask =
            suspend { answers.of(ByteArray(1), "whole page", usable) { "answer ${asked.size}".also { asked += "q" } } }
        val _ = ask()

        val got = runCatching { ask() }

        (got.getOrNull() ?: (got.exceptionOrNull() as? TranslationFailure)?.code?.name ?: "nothing") shouldBe second
        asked.size shouldBe askedTimes
    }

    // Cut off at its cap, a reply is one nothing can be read from, so a reader's second ask is its one re-ask
    @Test
    fun `an answer the engine could not read is no answer, and a free engine is asked once more`() = runTest {
        val answers = ImageAnswers(storage.session(), "reader", PaidRequests(), null, { true }) { true }
        val first = answers.of(ByteArray(1), "whole page", { it }) {
            asked += "q"
            throw TranslationFailure("cut off", TranslationResult.ErrorCode.BAD_ANSWER)
        }

        val second = answers.of(ByteArray(1), "whole page", { it }) { "answer".also { asked += "q" } }

        first shouldBe null
        second shouldBe "answer"
        asked.size shouldBe 2
    }

    @Test
    fun `a question an engine that charges never answered is not asked again in the run`() = runTest {
        val answers = ImageAnswers(storage.session(), "reader", PaidRequests(), null, { true }) { false }
        val _ = runCatching { answers.of(ByteArray(1), "whole page", { it }) { error("server down") } }

        val again = runCatching { answers.of(ByteArray(1), "whole page", { it }) { "answer".also { asked += "q" } } }

        (again.exceptionOrNull() as TranslationFailure).code shouldBe TranslationResult.ErrorCode.BAD_ANSWER
        asked shouldBe emptyList()
    }
}
