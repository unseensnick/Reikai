@file:OptIn(EngineTransport::class)

package reikai.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.metered

/** The one path every engine request takes, over a fake engine answering one text a request. */
class PaidRequestsTest {

    private class Engine(override val chargesPerUse: Boolean = false) : TranslationEngine {
        override val id = 1L
        override val name = "Engine"
        override val requiresApiKey = false
        override val isOffline = true
        override val tags = TagHandling.AS_WRITTEN
        override val batchCount = 1
        val requests = mutableListOf<List<String>>()
        var gaps = emptySet<String>()

        override suspend fun translate(request: TranslationRequest): TranslationResult {
            requests += request.texts
            // As an AI server reports a request's tokens
            metered(10, 5)
            return TranslationResult.Success(request.texts.map { it.takeIf { _ -> it !in gaps }?.let { t -> "EN $t" } })
        }
    }

    private val chapter = ChapterKey(StoredType.NOVELS, 1)
    private val kept = mutableMapOf<String, String>()

    private suspend fun PaidRequests.ask(engine: TranslationEngine, vararg texts: String) = texts(
        engine,
        texts.map { Ask(it, "key $it") },
        { TranslationRequest(it, "ko", "en") },
        cached = { asks -> asks.filter { it.key in kept }.associateWith { kept.getValue(it.key) } },
        judge = { _, answer -> answer },
        store = { answers -> answers.forEach { (ask, answer) -> kept[ask.key] = answer } },
        chapter = chapter,
    )

    // 가 kept, 나 answered, 다 left out and asked again once: three requests, of three units, one of them a re-ask
    @Test
    fun `a chapter's spend counts requests, units sent, kept units, re-asks and the tokens engines report`() = runTest {
        val paid = PaidRequests()
        val engine = Engine().apply { gaps = setOf("다") }
        kept["key 가"] = "EN 가"
        val _ = paid.ask(engine, "가", "나", "다")

        paid.spend.value[chapter] shouldBe Spend(
            requests = 3,
            units = 3,
            cached = 1,
            reasked = 1,
            promptTokens = 30,
            answerTokens = 15,
        )
    }

    // An engine with no HTTP layer of its own is still refused at the next request once nobody agreed to pay it
    @Test
    fun `an engine that starts charging mid-call is sent nothing more until a tap agrees to it`() = runTest {
        val engine = Engine(chargesPerUse = true)
        var agreed = true
        val gate = SpendGate({ true }) { agreed }

        val asked = withContext(gate) {
            PaidRequests().texts(
                engine,
                listOf(Ask("가", "가"), Ask("나", "나")),
                { TranslationRequest(it, "ko", "en") },
                cached = { emptyMap() },
                judge = { _, answer -> answer.also { agreed = false } },
                store = {},
            )
        }

        engine.requests shouldBe listOf(listOf("가"))
        asked.end shouldBe Asked.End.Stopped(notAgreed = true)
    }
}
