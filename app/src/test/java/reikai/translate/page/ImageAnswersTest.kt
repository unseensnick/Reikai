package reikai.translate.page

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.entry.EntryId
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationCacheRepository
import reikai.domain.translate.TranslationFilesStub
import reikai.translate.PaidRequests
import reikai.translate.TranslatedChapter
import reikai.translate.TranslationStorage
import reikai.translate.engine.AiContract
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult

class ImageAnswersTest {

    private val cache = MemoryTranslationCache()
    private val storage = TranslationStorage(
        cache,
        object : TranslationFilesStub() {
            override suspend fun read(chapter: TranslatedChapter, to: String) = emptyMap<String, String>()

            override suspend fun write(chapter: TranslatedChapter, to: String, entries: Map<String, String>) = true
        },
        NoPendingCarries,
    )
    private val asked = mutableListOf<String>()

    private suspend fun ImageAnswers.ask(prompt: String) = of(ByteArray(1), prompt, { it }) {
        "answer ${asked.size}".also {
            asked +=
                prompt
        }
    }

    // An answer kept before keys were made from what is sent, under the reader's key with the chapter's old epoch
    @ParameterizedTest(name = "old read key {0}: asked {1}")
    @CsvSource("reader\u0000e, 0", "reader\u0000other, 1")
    fun `an answer kept under the old read key is replayed and kept under the new one`(old: String, times: Int) =
        runTest {
            val _ = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                old,
                null,
                PaidRequests(),
                { true },
            ) { true }
                .ask("whole page")
            asked.clear()

            val answers = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "reader",
                "reader\u0000e",
                PaidRequests(),
                {
                    true
                },
            ) { true }
            val _ = answers.ask("whole page")
            val _ = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "reader",
                null,
                PaidRequests(),
                { true },
            ) { true }
                .ask("whole page")

            asked.size shouldBe times
        }

    // Delete translation and Translate again find a page's answers by the chapter they were kept for
    @Test
    fun `an answer is kept as its chapter's, so forgetting the chapter asks it again`() = runTest {
        val _ = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { true }
            .ask("whole page")

        val _ = storage.forget(listOf(IMAGE_CHAPTER)) {}
        val _ = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            storage.planStamp(),
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { true }
            .ask("whole page")

        asked.size shouldBe 2
    }

    @Test
    fun `a run after a failure is answered what the engine already answered, without asking it`() = runTest {
        val _ = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { true }.ask("whole page")

        val replayed = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            {
                true
            },
        ) { true }.ask("whole page")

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
        val answers = { key: String ->
            ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                key,
                null,
                PaidRequests(),
                { true },
            ) { true }
        }
        val _ = answers("reader").of(byteArrayOf(1), "whole page", { it }) { "first".also { asked += "1" } }

        val _ = answers(readKey).of(byteArrayOf(image), "whole page", { it }) {
            "second".also { asked += "2" }
        }

        asked.size shouldBe times
    }

    // A run waiting on the question asked under the old settings is under them too: the answer was paid for once, so it
    // gets nothing rather than paying again, and plans again under the new settings
    @Test
    fun `a run waiting on a question answered as the reader's settings changed pays nothing for it`() = runTest {
        val paid = PaidRequests()
        val held = CompletableDeferred<Unit>()
        val owner = async {
            ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, paid, {
                false
            }) { true }
                .of(ByteArray(1), "whole page", { it }) { held.await().let { "answer" }.also { asked += "1" } }
        }
        runCurrent()
        val waiter = async {
            ImageAnswers(storage.session(), IMAGE_CHAPTER, "en", Long.MAX_VALUE, "reader", null, paid, {
                false
            }) { true }
                .of(ByteArray(1), "whole page", { it }) { "answer".also { asked += "2" } }
        }
        runCurrent()

        held.complete(Unit)
        val _ = owner.await()

        (waiter.await() to asked) shouldBe (null to listOf("1"))
    }

    // The reader's model switched while a question was out: its answer is the other model's, so a later run asks again
    @ParameterizedTest(name = "settings unchanged {0}: asked {1}")
    @CsvSource("true, 1", "false, 2")
    fun `an answer given as the reader's settings changed is not kept for a later run`(unchanged: Boolean, times: Int) =
        runTest {
            val _ = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "reader",
                null,
                PaidRequests(),
                {
                    unchanged
                },
            ) { true }.ask("whole page")

            val _ = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "reader",
                null,
                PaidRequests(),
                { true },
            ) { true }.ask("whole page")

            asked.size shouldBe times
        }

    @Test
    fun `an answer a question cannot use, kept before it judged its answers, is asked again rather than replayed`() =
        runTest {
            val _ = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "reader",
                null,
                PaidRequests(),
                {
                    true
                },
            ) { true }.of(ByteArray(1), "re-read", {
                it
            }) { "" }

            val again = ImageAnswers(
                storage.session(),
                IMAGE_CHAPTER,
                "en",
                Long.MAX_VALUE,
                "reader",
                null,
                PaidRequests(),
                {
                    true
                },
            ) { true }.of(ByteArray(1), "re-read", {
                it.takeIf(String::isNotBlank)
            }) {
                "You"
            }

            again shouldBe "You"
        }

    // A name learned on an earlier page, or one the user set since, changes the names a question lists, not the question
    @Test
    fun `a question asked again with other names listed is answered what was already paid for`() = runTest {
        val _ = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            {
                true
            },
        ) { true }.ask("whole page" + AiContract.NAMES)

        val replayed = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { true }
            .ask("whole page" + AiContract.spellings(listOf("상원" to "Sangwon")) + AiContract.NAMES)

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
        val answers = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { mayAskAgain }
        val usable = { answer: String -> answer.takeIf { firstUsable || it != "answer 0" } }
        val ask =
            suspend { answers.of(ByteArray(1), "whole page", usable) { "answer ${asked.size}".also { asked += "q" } } }
        val _ = ask()

        val got = runCatching { ask() }

        (got.getOrNull() ?: (got.exceptionOrNull() as? TranslationFailure)?.code?.name ?: "nothing") shouldBe second
        asked.size shouldBe askedTimes
    }

    // Taken only as it is asked for again, by when the reader's model was switched: the answer is the other model's
    @ParameterizedTest(name = "settings unchanged {0}: asked {1}")
    @CsvSource("true, 1", "false, 2")
    fun `an answer replayed in its run after the reader's settings changed is not kept for a later one`(
        unchanged: Boolean,
        times: Int,
    ) = runTest {
        var stands = true
        fun answers() = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { stands },
        ) { false }
        val first = answers()
        val _ = first.of(ByteArray(1), "whole page", { null }) { "answer".also { asked += "q" } }
        stands = unchanged
        first.of(ByteArray(1), "whole page", { it }) { error("Paid for already") } shouldBe "answer"
        stands = true

        val _ = answers().ask("whole page")

        asked.size shouldBe times
    }

    // Cut off at its cap, a reply is one nothing can be read from, so a reader's second ask is its one re-ask
    @Test
    fun `an answer the engine could not read is no answer, and a free engine is asked once more`() = runTest {
        val answers = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { true }
        val first = answers.of(ByteArray(1), "whole page", { it }) {
            asked += "q"
            throw TranslationFailure("cut off", TranslationResult.ErrorCode.CUT_OFF)
        }

        val second = answers.of(ByteArray(1), "whole page", { it }) { "answer".also { asked += "q" } }

        first shouldBe null
        second shouldBe "answer"
        asked.size shouldBe 2
    }

    @Test
    fun `a question an engine that charges never answered is not asked again in the run`() = runTest {
        val answers = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { false }
        val _ = runCatching { answers.of(ByteArray(1), "whole page", { it }) { error("server down") } }

        val again = runCatching { answers.of(ByteArray(1), "whole page", { it }) { "answer".also { asked += "q" } } }

        (again.exceptionOrNull() as TranslationFailure).code shouldBe TranslationResult.ErrorCode.BAD_ANSWER
        asked shouldBe emptyList()
    }

    // A failure that was no reply stays unreadable here, or a page asking again would be cut short by it
    @ParameterizedTest(name = "failed as {0}: named {1}")
    @CsvSource(
        "CUT_OFF, CUT_OFF",
        "DECLINED, DECLINED",
        "BAD_ANSWER, BAD_ANSWER",
        "NETWORK_ERROR, BAD_ANSWER",
        "RATE_LIMITED, BAD_ANSWER",
    )
    fun `a question an engine that charges failed is named as it failed when asked again in the run`(
        failed: TranslationResult.ErrorCode,
        named: TranslationResult.ErrorCode,
    ) = runTest {
        val answers = ImageAnswers(
            storage.session(),
            IMAGE_CHAPTER,
            "en",
            Long.MAX_VALUE,
            "reader",
            null,
            PaidRequests(),
            { true },
        ) { false }
        suspend fun ask() = answers.of(ByteArray(1), "whole page", { it }) {
            asked += "q"
            throw TranslationFailure("as the engine put it", failed)
        }
        val _ = runCatching { ask() }

        val again = runCatching { ask() }

        (again.exceptionOrNull() as TranslationFailure).code shouldBe named
        asked.size shouldBe 1
    }
}

/** The chapter a test's image answers are kept as, which no forget reaches. */
internal val IMAGE_CHAPTER = TranslatedChapter(EntryId.Manga(1), 1, "src", "/s", "C", "/c")
