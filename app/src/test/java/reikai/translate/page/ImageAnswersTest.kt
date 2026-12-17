package reikai.translate.page

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.translate.TranslationCacheRepository
import reikai.translate.TranslationStorage
import reikai.translate.engine.AiEngine

class ImageAnswersTest {

    private class Cache : TranslationCacheRepository {
        val rows = mutableMapOf<String, String>()
        override suspend fun get(keys: Collection<String>) = rows.filterKeys { it in keys }
        override suspend fun put(entries: Map<String, String>) = rows.putAll(entries)
        override suspend fun clear() = rows.clear()
    }

    private val storage = TranslationStorage(Cache(), mockk(relaxed = true))
    private val asked = mutableListOf<String>()

    private suspend fun ImageAnswers.ask(prompt: String) = of(ByteArray(1), prompt, { true }) {
        "answer ${asked.size}".also {
            asked +=
                prompt
        }
    }

    @Test
    fun `a run after a failure is answered what the engine already answered, without asking it`() = runTest {
        val _ = ImageAnswers(storage.session(), "reader").ask("whole page")

        val replayed = ImageAnswers(storage.session(), "reader").ask("whole page")

        (replayed to asked) shouldBe ("answer 0" to listOf("whole page"))
    }

    @Test
    fun `an answer a question cannot use, kept before it judged its answers, is asked again rather than replayed`() =
        runTest {
            val _ = ImageAnswers(storage.session(), "reader").of(ByteArray(1), "re-read", { true }) { "" }

            val again = ImageAnswers(storage.session(), "reader").of(ByteArray(1), "re-read", { it.isNotBlank() }) {
                "You"
            }

            again shouldBe "You"
        }

    // A name learned on an earlier page, or one the user set since, changes the names a question lists, not the question
    @Test
    fun `a question asked again with other names listed is answered what was already paid for`() = runTest {
        val _ = ImageAnswers(storage.session(), "reader").ask("whole page" + AiEngine.NAMES)

        val replayed = ImageAnswers(storage.session(), "reader")
            .ask("whole page" + AiEngine.spellings(listOf("상원" to "Sangwon")) + AiEngine.NAMES)

        (replayed to asked.size) shouldBe ("answer 0" to 1)
    }

    @Test
    fun `a question asked again in one run goes to the engine again`() = runTest {
        val answers = ImageAnswers(storage.session(), "reader")
        val _ = answers.ask("whole page")

        answers.ask("whole page") shouldBe "answer 1"
    }
}
