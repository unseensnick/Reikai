@file:OptIn(EngineTransport::class)

package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.LearnedName
import reikai.translate.engine.Meter
import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationHttp
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode

/** One text a request sends, and the key its answer is kept under, which claims it while it is out. */
data class Ask(val text: String, val key: String)

/** What a call of [PaidRequests.texts] came to: each ask answered, by the form [store] kept, the names met, its end. */
class Asked(val answers: Map<Ask, String>, val names: List<LearnedName>, val end: Asked.End?) {
    sealed interface End {
        /** Nobody wants the rest, or nobody agreed to pay the engine it charges for ([notAgreed]). */
        data class Stopped(val notAgreed: Boolean) : End

        data class Failed(val error: TranslationResult.Error) : End

        /** The engine's settings changed while a request was out, so its answer was not this call's to keep. */
        data object SettingsChanged : End
    }
}

/** What a chapter's requests came to, summed over every call made for it, as engines report their tokens. */
data class Spend(
    val requests: Int = 0,
    /** Texts sent, one asked again counted again. */
    val units: Int = 0,
    /** Texts found kept, so not sent. */
    val cached: Int = 0,
    /** Texts sent a second time; never a third. */
    val reasked: Int = 0,
    val promptTokens: Long = 0,
    val answerTokens: Long = 0,
)

/**
 * The one path every engine request takes, text and image alike: each unit looked up where it is kept, the misses
 * claimed by key so another call needing one waits for its answer rather than paying for it, only those sent, each
 * answer judged by the caller's one rule and kept the moment its request lands, a chunk's failures asked again once in
 * one request (never of an engine that charges), and the claims let go. Engines supply only the request
 * ([EngineTransport]).
 */
@Inject
@SingleIn(AppScope::class)
class PaidRequests {
    // Each key out with an engine to its claim's end: true once it was sent, false when let go unsent
    private val out = mutableMapOf<String, CompletableDeferred<Boolean>>()

    /** Each chapter's requests so far this process, for a screen to show what a chapter cost. */
    val spend: StateFlow<Map<ChapterKey, Spend>>
        field = MutableStateFlow(emptyMap())

    /**
     * [asks] answered by [engine], in batches its limits allow, each built by [request]. [cached] gives what is kept
     * for asks, as the kept form; [judge] makes an answer's kept form or refuses it, and [store] keeps a request's
     * judged answers as it lands. A refused or missing ask is asked again as [again] says, once; an answer no text can
     * be matched to, each of its texts alone. Answers given under another engine key than [under] are not kept.
     */
    suspend fun texts(
        engine: TranslationEngine,
        asks: List<Ask>,
        request: (List<String>) -> TranslationRequest,
        cached: suspend (List<Ask>) -> Map<Ask, String>,
        judge: suspend (Ask, String) -> String?,
        store: suspend (Map<Ask, String>) -> Unit,
        again: (Ask, String?) -> List<Ask> = { ask, _ -> listOf(ask) },
        chapter: ChapterKey? = null,
        under: String = engine.cacheKey,
    ): Asked = Texts(engine, request, cached, judge, store, chapter, under).run(asks.distinctBy { it.key }, again)

    /**
     * [texts] for a caller that keeps nothing (a test of the engine, or a test of this path): every text is its own
     * key, any answer is taken, and the result reads as an engine's whole answer would.
     */
    suspend fun translate(engine: TranslationEngine, request: TranslationRequest): TranslationResult {
        val asks = request.texts.mapIndexed { i, text -> Ask(text, "$i\u0000$text") }
        val asked = texts(engine, asks, { request.copy(texts = it) }, { emptyMap() }, { _, it -> it }, {})
        val texts = asks.map { asked.answers[it] }
        return when (val end = asked.end) {
            null -> TranslationResult.Success(texts, asked.names)
            is Asked.End.Failed -> if (texts.all {
                    it == null
                }
            ) {
                end.error
            } else {
                TranslationResult.Partial(texts, end.error)
            }
            else -> TranslationResult.Partial(texts, null, asked.names)
        }
    }

    /**
     * One question by [key]: [cached]'s kept reply, else the reply [ask] gets, kept by [keep] where [takes] it. A
     * question out for another call is waited for, and that call's reply taken or nothing (null), never asked again.
     */
    suspend fun question(
        key: String,
        cached: suspend () -> String?,
        takes: (String) -> Boolean,
        keep: suspend (String) -> Unit,
        chapter: ChapterKey?,
        ask: suspend () -> String,
    ): String? {
        cached()?.let { return it.also { record(chapter) { s -> s.copy(cached = s.cached + 1) } } }
        while (true) {
            val (own, theirs) = claim(listOf(key))
            if (own.isNotEmpty()) {
                var sent = false
                try {
                    // Another call may have kept one since
                    cached()?.let { return it }
                    val meter = Meter()
                    val reply = withContext(meter) { ask() }
                    sent = true
                    record(chapter) { it.copy(requests = it.requests + 1, units = it.units + 1).metered(meter) }
                    if (takes(reply)) keep(reply)
                    return reply
                } finally {
                    release(own, if (sent) own else emptyList())
                }
            }
            if (theirs.getValue(key).await()) return cached()
        }
    }

    /** Counts [count] units a caller found kept before it asked, as a chapter's cache hits. */
    fun found(chapter: ChapterKey, count: Int) {
        if (count > 0) record(chapter) { it.copy(cached = it.cached + count) }
    }

    private fun record(chapter: ChapterKey?, change: (Spend) -> Spend) {
        if (chapter != null) spend.update { it + (chapter to change(it[chapter] ?: Spend())) }
    }

    private fun Spend.metered(meter: Meter) =
        copy(promptTokens = promptTokens + meter.prompt, answerTokens = answerTokens + meter.answer)

    /** Of [keys], those now claimed for this call, and the others' claims to wait on. */
    private fun claim(keys: List<String>) = synchronized(out) {
        val (theirs, own) = keys.partition { it in out }
        own.forEach { out[it] = CompletableDeferred() }
        own to theirs.associateWith { out.getValue(it) }
    }

    private fun release(keys: List<String>, sent: Collection<String>) = synchronized(out) {
        keys.forEach { out.remove(it)?.complete(it in sent) }
    }

    private inner class Texts(
        val engine: TranslationEngine,
        val request: (List<String>) -> TranslationRequest,
        val cached: suspend (List<Ask>) -> Map<Ask, String>,
        val judge: suspend (Ask, String) -> String?,
        val store: suspend (Map<Ask, String>) -> Unit,
        val chapter: ChapterKey?,
        val under: String,
    ) {
        val answers = LinkedHashMap<Ask, String>()
        val names = mutableListOf<LearnedName>()
        var end: Asked.End? = null

        // Keys another call asked while this one waited: not this call's to pay for again, answered or not
        val waited = mutableSetOf<String>()

        // What the first requests left: a text missing or refused, with its answer, and texts no answer could be
        // matched to, which are asked again alone
        val failed = mutableListOf<Pair<Ask, String?>>()
        val unmatched = mutableListOf<Ask>()

        // An answer the re-ask could not match either: the engine failed those texts, though the call went on
        var unreadable: TranslationResult.Error? = null

        suspend fun run(asks: List<Ask>, again: (Ask, String?) -> List<Ask>): Asked {
            val kept = cached(asks)
            answers += kept
            record(chapter) { it.copy(cached = it.cached + kept.size) }
            round(asks.filter { it !in kept }, alone = false, reask = false)
            // The one re-ask, of a free engine only: an engine that charges is never sent the same work without a tap
            if (end == null && Spending.mayAskAgain(engine)) {
                val retry = failed.flatMap { (ask, answer) -> again(ask, answer) }.distinctBy { it.key }
                    .filter { it !in answers && it.key !in waited }
                val alone = unmatched.filter { it !in answers }
                round(retry, alone = false, reask = true)
                round(alone, alone = true, reask = true)
            }
            return Asked(answers.toMap(), names.distinctBy { it.source }, end ?: unreadable?.let(Asked.End::Failed))
        }

        private suspend fun round(asks: List<Ask>, alone: Boolean, reask: Boolean) {
            var left = asks
            while (left.isNotEmpty() && end == null) {
                val (own, theirs) = claim(left.map { it.key })
                val owned = left.filter { it.key in own }
                val sent = mutableListOf<String>()
                try {
                    val since = if (owned.isEmpty()) emptyMap() else cached(owned)
                    answers += since
                    record(chapter) { it.copy(cached = it.cached + since.size) }
                    send(owned.filter { it !in since }, alone, reask, sent)
                } finally {
                    release(own, sent)
                }
                // A text out with another call is waited for and read back; one it let go unsent is claimed again
                val unsent = theirs.filterValues { !it.await() }.keys
                val asked = left.filter { it.key in theirs && it.key !in unsent }
                waited += asked.map { it.key }
                if (asked.isNotEmpty()) answers += cached(asked)
                left = left.filter { it.key in unsent && it !in answers }
            }
        }

        private suspend fun send(asks: List<Ask>, alone: Boolean, reask: Boolean, sent: MutableList<String>) {
            for (batch in batchesOf(asks, alone)) {
                if (end != null) return
                val meter = Meter()
                val result = try {
                    currentCoroutineContext()[SpendGate]?.check(engine)
                    withContext(meter) { engine.translate(request(batch.map { it.text })) }
                } catch (e: Stopped) {
                    end = Asked.End.Stopped(e.notAgreed)
                    return
                }
                sent += batch.map { it.key }
                record(chapter) {
                    it.copy(
                        requests = it.requests + 1,
                        units = it.units + batch.size,
                        reasked = it.reasked + if (reask) batch.size else 0,
                    ).metered(meter)
                }
                // The engine read its settings as it sent, so an answer under changed ones is not this key's
                if (engine.cacheKey != under) {
                    end = Asked.End.SettingsChanged
                    return
                }
                read(batch, result, reask)
            }
        }

        private suspend fun read(batch: List<Ask>, result: TranslationResult, reask: Boolean) {
            val texts = when (result) {
                is TranslationResult.Success -> result.texts
                is TranslationResult.Partial -> result.texts
                is TranslationResult.Error -> null
            }?.takeIf { it.size == batch.size }
            if (texts == null) {
                val error = result as? TranslationResult.Error
                    ?: TranslationResult.Error("The answer holds another number of texts", ErrorCode.BAD_ANSWER)
                when {
                    error.code != ErrorCode.BAD_ANSWER -> end = Asked.End.Failed(error)
                    // An answer no text can be matched to goes back a text at a time, the free engine's one re-ask
                    !reask && Spending.mayAskAgain(engine) -> unmatched += batch
                    !reask -> end = Asked.End.Failed(error)
                    else -> unreadable = error
                }
                return
            }
            val landed = LinkedHashMap<Ask, String>()
            batch.zip(texts).forEach { (ask, answer) ->
                val kept = answer?.let { judge(ask, it) }
                if (kept != null) {
                    landed[ask] = kept
                } else if (!reask) {
                    failed += ask to answer
                }
            }
            names += (result as? TranslationResult.Success)?.names ?: (result as TranslationResult.Partial).names
            // Kept as it lands: a failure, a stop or a cancel after this request costs none of it
            if (landed.isNotEmpty()) {
                store(landed)
                answers += landed
            }
            if (result is TranslationResult.Partial) end = result.error?.let(Asked.End::Failed) ?: cutShort()
        }

        // Cut short with no error: stopped, or refused for want of a tap where it still is wanted
        private suspend fun cutShort(): Asked.End {
            val gate = currentCoroutineContext()[SpendGate]
            return Asked.End.Stopped(gate != null && gate.isOpen() && engine.chargesPerUse && !gate.mayPay(engine))
        }

        private fun batchesOf(asks: List<Ask>, alone: Boolean): List<List<Ask>> {
            if (alone) return asks.map(::listOf)
            var at = 0
            return TranslationHttp.batches(asks.map { it.text }, engine.batchCount, engine.batchChars)
                .map { asks.subList(at, at + it.size).also { _ -> at += it.size } }
        }
    }
}
