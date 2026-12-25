package reikai.translate

import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The engines a tap agreed to pay, each as [Spending.payee] names it and joined as [TranslationPlanning.Global.billing]
 * joins names: its own type, so an agreement is never compared with a name an ask shows.
 */
@JvmInline
value class Payees(val joined: String)

/**
 * One tap, and what it paid for to no use, which only another tap asks again: each question, where it was asked, and
 * for the text answers an engine cuts off at its cap, its stop. One such answer costs a whole cap and ends only what
 * asked it, as one odd page must not keep the pages after it from being asked; two with no text answered whole between
 * them are a model that runs away on whatever it is sent ([CutOffs]). Lost as the app is killed, but for what the
 * chapter keeps itself ([SpentAnswers]). [onEnding] is told once each way it ends, and [among] counts its cut-off
 * answers with those of the taps beside it (the queue's, a [SeriesTap]'s), whose stop is its own too.
 */
class Tap(
    private val among: CutOffs? = null,
    /**
     * Whether the user tapped the chapter itself just now, which asks again for what any tap before paid for to no use;
     * not one an agreement for more chapters gives it, or one read back after a restart.
     */
    onChapter: Boolean = true,
    private val onEnding: (Ending) -> Unit = {},
) : TapRecord {
    /** Why a tap pays for no more. */
    enum class Ending {
        /** [unstored]. */
        UNSTORED,

        /** [close]d. */
        CLOSED,

        /** An engine it agreed to pay refused its key, as it would for every chapter. */
        KEY_REFUSED,
    }

    override val taps get() = setOf(this)

    /** When the user tapped the chapter itself, by [tick]; null where they did not. */
    val tappedAt: Long? = if (onChapter) tick() else null

    /** The name jobs no engine answered, by their chapter's place and their keys, one that is free included. */
    val unanswered: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // The questions an engine that charges answered to no use, each by its place and key
    private val spent = ConcurrentHashMap<String, Unusable>()

    // The places a chapter of which came to its end with every part left answered to no use, each with what that was
    private val closed = ConcurrentHashMap<String, Unusable>()

    // Whichever run asked
    private val cutOffs = CutOffs()

    // Stopped by its own count, an engine still takes questions about images; by the count of the taps beside it, none
    override fun refusal(engine: TranslationEngine, question: String?, text: Boolean) =
        question?.let { spent[it] ?: closed[placeOf(it)] }
            ?: STOPPED.takeIf { (text && cutOffs.isStopped(engine)) || among?.isStopped(engine) == true }

    override suspend fun unusable(engine: TranslationEngine, questions: Map<String, Unusable>, text: Boolean) =
        spent.putAll(questions)

    override fun cutOff(engine: TranslationEngine) {
        cutOffs.cutOff(engine, this)
        among?.cutOff(engine, this)
    }

    override fun whole(engine: TranslationEngine) {
        cutOffs.whole(engine)
        among?.whole(engine)
    }

    /**
     * The chapter at [place] came to its end short only of what engines answered to no use, [error] the first of it:
     * nothing more of it is asked, what no run reached included, so opened again it says so and waits for Retry.
     */
    fun close(place: String, error: TranslationResult.ErrorCode?) {
        closed[place] = closedBy(error)
        onEnding(Ending.CLOSED)
    }

    /** An engine it agreed to pay refused its key. */
    fun keyRefused() = onEnding(Ending.KEY_REFUSED)

    /**
     * Whether an answer paid for under it could be kept nowhere, as the phone is full: its chapter run again would pay
     * for the same answers, so it pays for no later run.
     */
    @Volatile
    var unstored = false
        set(value) {
            val first = value && !field
            field = value
            if (first) onEnding(Ending.UNSTORED)
        }

    companion object {
        private val clock = AtomicLong()

        /** The next moment of a clock that only goes forward, while the app runs, for taps and what they pay for. */
        fun tick() = clock.incrementAndGet()

        private val STOPPED = Unusable(
            TranslationResult.Error(Stopped(cutOff = true).message.orEmpty(), TranslationResult.ErrorCode.CUT_OFF),
        )
    }
}

/**
 * The text answers each engine cut off in a row, in the order they arrive: the [MOST]th stops it, for the tap or the
 * queue that counts them. [onStopped] is told the tap that gave it, and each cut-off after it.
 */
class CutOffs(private val onStopped: (Tap) -> Unit = {}) {
    private val inARow = ConcurrentHashMap<String, Int>()

    fun isStopped(engine: TranslationEngine) = (inARow[engine.cacheKey] ?: 0) >= MOST

    fun cutOff(engine: TranslationEngine, tap: Tap) {
        val count = inARow.merge(engine.cacheKey, 1, Int::plus) ?: 0
        if (count >= MOST) onStopped(tap)
    }

    /** An answer of [engine]'s gave all it was asked for: the row ends, but one already stopped stays so. */
    fun whole(engine: TranslationEngine) {
        inARow.computeIfPresent(engine.cacheKey) { _, count -> count.takeIf { it >= MOST } }
    }

    fun clear() = inARow.clear()

    private companion object {
        const val MOST = 2
    }
}

/** A tap on a chapter, and the engines it agreed to pay. */
data class TapAsk(val payees: Payees, val tap: Tap = Tap())

/**
 * What a caller may spend, read live at each request so a charge that starts mid-run is refused rather than paid:
 * nothing beyond what is kept, or what a tap agreed to.
 */
sealed interface Consent {

    /** Shows what is kept and asks no engine. */
    data object KeptOnly : Consent

    /**
     * May ask a free engine, and a charging one only if [engines] holds it and [tap], which remembers it, is there; a
     * run adds what its chapter was paid for to no use before ([spent]).
     */
    class Agreed(
        val tap: Tap? = null,
        private val spent: SpentAnswers? = null,
        val engines: () -> Payees?,
    ) : Consent {
        override val record = tap?.let { spent?.over(it) ?: it } ?: TapRecord.None

        fun with(spent: SpentAnswers) = Agreed(tap, spent, engines)
    }

    /** The consent of every caller of a part shared between runs, as [gate] reads and tells them. */
    class Shared(val gate: SpendGate) : Consent {
        override val record get() = gate.record
    }

    /** What this may not be asked again, being paid for to no use. */
    val record: TapRecord get() = TapRecord.None

    /** An answer paid for under this could be kept nowhere, so its taps pay for no other run ([Tap.unstored]). */
    fun unstored() = when (this) {
        KeptOnly -> Unit
        is Agreed -> tap?.unstored = true
        is Shared -> gate.unstored()
    }

    /** Whether [engine] may be asked now: it costs nothing, or a tap agreed to pay it. */
    fun mayPay(engine: TranslationEngine) = when (this) {
        KeptOnly -> false
        is Agreed ->
            !engine.chargesPerUse ||
                (tap != null && TranslationPlanning.covers(engines(), Payees(Spending.payee(engine))))
        is Shared -> gate.mayPay(engine)
    }

    companion object {
        /** Free engines only: nobody agreed to pay one that charges. */
        val FREE: Consent = Agreed { null }

        /**
         * What an export may spend under [ask], the one tap its whole run shares, while [now] charges: once an engine it
         * never agreed to does, or nothing could keep an answer it paid for, the rest is exported from what is kept.
         */
        fun ofExport(ask: TapAsk?, now: Payees?): Consent {
            val agreed = { ask?.payees.takeUnless { ask?.tap?.unstored == true } }
            return if (TranslationPlanning.covers(agreed(), now)) Agreed(ask?.tap, engines = agreed) else KeptOnly
        }
    }
}
