@file:OptIn(EngineTransport::class)

package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.LearnedName
import reikai.translate.engine.Meter
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.Spending
import reikai.translate.engine.TagMarkup
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationHttp
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.Broken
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
 * ([EngineTransport]). A claim lasts to the end of its owner's call, re-ask included, and is let go as answered (a
 * waiter reads what is kept) or not (the first waiter asks): translation.md, "One path for paid requests".
 */
@Inject
@SingleIn(AppScope::class)
class PaidRequests {
    // Each key out with an engine to its claim's end: whether the engine answered it
    private val out = mutableMapOf<String, CompletableDeferred<Boolean>>()

    /** Each chapter's requests so far this process, for a screen to show what a chapter cost. */
    val spend: StateFlow<Map<ChapterKey, Spend>>
        field = MutableStateFlow(emptyMap())

    /**
     * [asks] answered by [engine], in batches its limits allow, each built by [request]. [cached] gives what is kept
     * for asks, as the kept form; [answered] is told each request's texts as its answer comes, but not a re-ask's;
     * [judge] makes an answer's kept form or refuses it, given it without the tags its text does not have
     * ([TagMarkup.cleaned]); [salvage] may keep a refused one, as it came; [store] keeps a request's answers as it lands.
     * A refused or missing ask is asked again as [again] says, once; an answer no text can be matched to, each of its
     * texts alone. Nothing is sent, or kept, once the engine's key is no longer [under].
     */
    suspend fun texts(
        engine: TranslationEngine,
        asks: List<Ask>,
        request: suspend (List<String>) -> TranslationRequest,
        cached: suspend (List<Ask>) -> Map<Ask, String>,
        judge: suspend (Ask, String) -> String?,
        store: suspend (Map<Ask, String>) -> Boolean,
        salvage: suspend (Ask, String) -> String? = { _, _ -> null },
        again: (Ask, String?) -> List<Ask> = { ask, _ -> listOf(ask) },
        chapter: ChapterKey? = null,
        under: String = engine.cacheKey,
        answered: (List<String>) -> Unit = {},
    ): Asked {
        val texts = Texts(engine, request, cached, judge, store, salvage, again, chapter, under, answered)
        return texts.run(asks.distinctBy { it.key })
    }

    /**
     * [texts] for a caller that keeps nothing (Settings' test of an engine): each text claimed under the engine's own
     * key, any answer taken, a failure as the engine's error, and a call cut short with what it got.
     */
    suspend fun translate(engine: TranslationEngine, request: TranslationRequest): TranslationResult {
        val asks = request.texts.mapIndexed { i, text -> Ask(text, "${engine.cacheKey}\u0000$i\u0000$text") }
        val asked = texts(engine, asks, { request.copy(texts = it) }, { emptyMap() }, { _, it -> it }, { true })
        val texts = asks.map { asked.answers[it] }
        return (asked.end as? Asked.End.Failed)?.error ?: TranslationResult.Success(texts, asked.names)
    }

    /**
     * One question by [key]: [cached]'s kept reply, else the reply [ask] gets, kept by [keep] where [takes] it. A
     * question out for another call is waited for, and that call's reply taken or nothing (null), never asked again;
     * one that call failed to get an answer to is asked here. [spent] is what this caller's tap already paid for the
     * question to no use, null for nothing: it ends the question as it did then, thrown where it failed, else its reply
     * or none, and counts as no request.
     */
    suspend fun question(
        key: String,
        cached: suspend () -> String?,
        takes: (String) -> Boolean,
        keep: suspend (String) -> Boolean,
        chapter: ChapterKey?,
        spent: () -> Unusable? = { null },
        ask: suspend () -> String,
    ): String? {
        cached()?.let { return it.also { record(chapter) { s -> s.copy(cached = s.cached + 1) } } }
        while (true) {
            val (own, theirs) = claim(listOf(key))
            if (own.isNotEmpty()) {
                var answered = false
                try {
                    // Another call may have kept one since
                    cached()?.let { return it.also { answered = true } }
                    // Let go unanswered, since a waiter may be under a tap that never paid for it
                    spent()?.let { before ->
                        before.error?.let { throw TranslationFailure(it.message, it.code) }
                        return before.reply
                    }
                    val meter = Meter()
                    var returned = false
                    val reply = try {
                        withContext(meter) { ask() }.also { returned = true }
                    } finally {
                        // A request the server answered and the engine then could not read still cost what it cost
                        if (returned || meter.responses > 0) record(chapter) { it.sent(meter, 1, reask = false) }
                    }
                    // One a fence refused to keep is let go unanswered, so a waiter asks rather than read nothing
                    answered = !takes(reply) || withContext(NonCancellable) { keep(reply) }
                    return reply
                } finally {
                    release(own) { answered }
                }
            }
            if (theirs.getValue(key).await()) return cached()
        }
    }

    /**
     * Settings' test of an image engine: [prompt] about [jpeg] asked once under the engine's [key], kept nowhere, so a
     * tap always asks; null where a tap of the same engine already had it out.
     */
    suspend fun testImage(engine: ReadsImages, key: String, jpeg: ByteArray, prompt: String): String? =
        question("$key\u0000$prompt", cached = { null }, takes = { false }, keep = { false }, chapter = null) {
            engine.askAboutImage(jpeg, prompt)
        }

    /** Counts [count] units a caller found kept before it asked, as a chapter's cache hits. */
    fun found(chapter: ChapterKey, count: Int) {
        if (count > 0) record(chapter) { it.copy(cached = it.cached + count) }
    }

    private fun record(chapter: ChapterKey?, change: (Spend) -> Spend) {
        if (chapter != null) spend.update { it + (chapter to change(it[chapter] ?: Spend())) }
    }

    // A request's cost: as many requests as the engine answered (a cut-off answer sent again is two), at least one
    private fun Spend.sent(meter: Meter, units: Int, reask: Boolean) = copy(
        requests = requests + maxOf(1, meter.responses),
        units = this.units + units,
        reasked = reasked + if (reask) units else 0,
        promptTokens = promptTokens + meter.prompt,
        answerTokens = answerTokens + meter.answer,
    )

    /** Of [keys], those now claimed for this call, and the others' claims to wait on. */
    private fun claim(keys: List<String>) = synchronized(out) {
        val (theirs, own) = keys.partition { it in out }
        own.forEach { out[it] = CompletableDeferred() }
        own to theirs.associateWith { out.getValue(it) }
    }

    private fun release(keys: Collection<String>, answered: (String) -> Boolean) = synchronized(out) {
        keys.forEach { out.remove(it)?.complete(answered(it)) }
    }

    private inner class Texts(
        val engine: TranslationEngine,
        val request: suspend (List<String>) -> TranslationRequest,
        val cached: suspend (List<Ask>) -> Map<Ask, String>,
        val judge: suspend (Ask, String) -> String?,
        val store: suspend (Map<Ask, String>) -> Boolean,
        val salvage: suspend (Ask, String) -> String?,
        val again: (Ask, String?) -> List<Ask>,
        val chapter: ChapterKey?,
        val under: String,
        val answered: (List<String>) -> Unit,
    ) {
        val answers = LinkedHashMap<Ask, String>()
        val names = mutableListOf<LearnedName>()
        var end: Asked.End? = null

        // This call's claims, each with whether the engine answered it (kept, or refused after its re-ask)
        val owned = mutableMapOf<String, Boolean>()

        // Others' claims on keys this call needs, waited on once its own are let go
        val theirs = mutableMapOf<Ask, Deferred<Boolean>>()

        // What the first requests left: a text missing or refused, with its answer, and texts whose answer could not be
        // read, which are asked again alone
        val failed = mutableListOf<Pair<Ask, String?>>()
        val unmatched = mutableListOf<Ask>()

        // An answer the re-ask could not read either: the engine failed those texts, though the call went on
        var unreadable: TranslationResult.Error? = null

        suspend fun run(asks: List<Ask>): Asked {
            val kept = cached(asks)
            answers += kept
            record(chapter) { it.copy(cached = it.cached + kept.size) }
            var left = asks.filter { it !in kept }
            while (left.isNotEmpty() && end == null) {
                try {
                    ask(left)
                } finally {
                    release(owned.keys) { owned.getValue(it) }
                }
                left = waited()
                owned.clear()
                theirs.clear()
            }
            return Asked(answers.toMap(), names.distinctBy { it.source }, end ?: unreadable?.let(Asked.End::Failed))
        }

        private suspend fun ask(asks: List<Ask>) {
            failed.clear()
            unmatched.clear()
            send(claimed(asks), alone = false, reask = false)
            // The one re-ask, of a free engine only: an engine that charges is never sent the same work without a tap
            if (end != null || !Spending.mayAskAgain(engine)) return
            val retry = failed.flatMap { (ask, answer) -> again(ask, answer) }.distinctBy { it.key }
            send(claimed(retry), alone = false, reask = true)
            send(claimed(unmatched.toList()), alone = true, reask = true)
        }

        // Of [asks] not yet answered, those this call now owns, a claim taken for each not already its own; one kept
        // by another call meanwhile is read back rather than sent
        private suspend fun claimed(asks: List<Ask>): List<Ask> {
            val open = asks.filter { it !in answers && it !in theirs }
            val (own, others) = claim(open.map { it.key }.filter { it !in owned })
            own.forEach { owned[it] = false }
            open.filter { it.key in others }.forEach { theirs[it] = others.getValue(it.key) }
            val fresh = open.filter { it.key in own }
            val since = if (fresh.isEmpty()) emptyMap() else cached(fresh)
            answers += since
            since.keys.forEach { owned[it.key] = true }
            record(chapter) { it.copy(cached = it.cached + since.size) }
            return open.filter { it.key in owned && it !in answers }
        }

        // Others' claims read back: answered ones from what is kept, and those let go unanswered to claim again
        private suspend fun waited(): List<Ask> {
            val unanswered = theirs.filterValues { !it.await() }.keys
            val read = theirs.keys - unanswered
            if (read.isNotEmpty()) answers += cached(read.toList())
            return unanswered.filter { it !in answers }
        }

        private suspend fun send(asks: List<Ask>, alone: Boolean, reask: Boolean) {
            val gate = currentCoroutineContext()[SpendGate]
            var refused: TranslationResult.Error? = null
            for (all in batchesOf(asks, alone)) {
                // The engine reads its settings as it sends, so none goes out once they changed from [under]
                if (end != null || engine.cacheKey != under) {
                    if (end == null) end = Asked.End.SettingsChanged
                    return
                }
                val meter = Meter()
                var batch = all
                val result = try {
                    gate?.check(engine)
                    // Those its tap paid for before, here and to no use, are not sent again, the others are
                    val before = all.associateWith { gate?.refusal(engine, it.key) }
                    batch = all.filter { before[it] == null }
                    refused = refused ?: before.values.firstNotNullOfOrNull { it?.error }
                    if (batch.isEmpty()) continue
                    withContext(meter) { engine.translate(request(batch.map { it.text })) }
                } catch (e: Stopped) {
                    // Its engine stopped, it ends as cut off, but nothing was paid for, so nothing is counted
                    end = if (e.cutOff) {
                        Asked.End.Failed(TranslationResult.Error(e.message.orEmpty(), ErrorCode.CUT_OFF))
                    } else {
                        Asked.End.Stopped(e.notAgreed)
                    }
                    return
                }
                record(chapter) { it.sent(meter, batch.size, reask) }
                // Changed while this one was out: answered under other settings, so neither kept nor counted as asked
                if (engine.cacheKey != under) {
                    end = Asked.End.SettingsChanged
                    return
                }
                read(batch, result, reask)
            }
            // As it ended when they were paid for; one left out or refused as no translation ended nothing
            if (end == null) end = refused?.let(Asked.End::Failed)
        }

        // Each paid for to no use, so not again here under the same tap
        private suspend fun spent(asks: List<Ask>, error: TranslationResult.Error?) {
            currentCoroutineContext()[SpendGate]?.unusable(engine, asks.associate { it.key to Unusable(error) })
        }

        // [asks] whose answer could not be read ([error]) go back a text at a time, the free engine's one re-ask; on an
        // engine that charges the call ends there, but where only quotes broke the answer, which costs no more than any
        private suspend fun unread(asks: List<Ask>, error: TranslationResult.Error, reask: Boolean, goesOn: Boolean) {
            when {
                reask -> unreadable = error
                Spending.mayAskAgain(engine) -> unmatched += asks
                !goesOn -> {
                    end = Asked.End.Failed(error)
                    spent(asks, error)
                    if (error.code == ErrorCode.CUT_OFF) currentCoroutineContext()[SpendGate]?.record?.cutOff(engine)
                }
            }
        }

        private suspend fun read(batch: List<Ask>, result: TranslationResult, reask: Boolean) {
            if (!reask) answered(batch.map { it.text })
            val texts = (result as? TranslationResult.Success)?.texts?.takeIf { it.size == batch.size }
            if (texts == null) {
                val error = result as? TranslationResult.Error
                    ?: TranslationResult.Error("The answer holds another number of texts", ErrorCode.BAD_ANSWER)
                if (error.code.isUnreadable) {
                    unread(batch, error, reask, goesOn = false)
                } else {
                    end = Asked.End.Failed(error)
                    if (error.code.isReply) spent(batch, error)
                    currentCoroutineContext()[SpendGate]?.failed(engine, error.code)
                }
                return
            }
            val broken = result.broken
            val landed = LinkedHashMap<Ask, String>()
            batch.zip(texts).forEach { (ask, answer) ->
                val kept = answer?.let {
                    TagMarkup.cleaned(ask.text, it)?.let { cleaned -> judge(ask, cleaned) } ?: salvage(ask, it)
                }
                if (kept != null) {
                    landed[ask] = kept
                } else if (answer != null || broken == null) {
                    owned[ask.key] = true
                    if (!reask) failed += ask to answer
                }
            }
            // Those a broken answer ends the call for are told why below
            spent(batch.filter { it !in landed }, error = null)
            names += result.names
            // Kept as it lands, whatever cancels the call meanwhile: a failure, a stop or a cancel after this request
            // costs none of it, and a key is let go as answered only once its answer is kept: one a fence refused (its
            // chapter deleted or translated again meanwhile) is let go unanswered, so a waiter asks rather than read nothing
            // Kept nowhere, as the phone is full, they still serve this call, which sends nothing more, and a waiter
            // is told answered, or it would pay with nowhere to keep it either
            if (landed.isNotEmpty()) {
                answers += landed
                val kept = try {
                    withContext(NonCancellable) { store(landed) }
                } catch (e: TranslationFailure) {
                    currentCoroutineContext()[SpendGate]?.unstored()
                    end = Asked.End.Failed(TranslationResult.Error(e.message.orEmpty(), e.code))
                    true
                }
                if (kept) landed.keys.forEach { owned[it.key] = true }
            }
            val missing = batch.filterIndexed { i, _ -> texts[i] == null }
            // Cut off past its last text, it gave all it was asked for, as a whole answer does
            if (broken == null || missing.isEmpty()) currentCoroutineContext()[SpendGate]?.record?.whole(engine)
            // Nothing storing the lines it gave ends the call whatever the rest of the answer was
            if (broken != null && missing.isNotEmpty() && end == null) {
                val code = if (broken == Broken.CUT_OFF) ErrorCode.CUT_OFF else ErrorCode.BAD_ANSWER
                val error = TranslationResult.Error(broken.message, code)
                unread(missing, error, reask, goesOn = broken == Broken.MISQUOTED)
            }
        }

        private fun batchesOf(asks: List<Ask>, alone: Boolean): List<List<Ask>> {
            if (alone) return asks.map(::listOf)
            var at = 0
            return TranslationHttp.batches(asks.map { it.text }, engine.batchCount, engine.batchChars)
                .map { asks.subList(at, at + it.size).also { _ -> at += it.size } }
        }
    }
}
