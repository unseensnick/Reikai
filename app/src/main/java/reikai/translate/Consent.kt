package reikai.translate

import reikai.translate.engine.Spending
import reikai.translate.engine.TranslationEngine
import java.util.concurrent.ConcurrentHashMap

/**
 * The engines a tap agreed to pay, each as [Spending.payee] names it and joined as [TranslationPlanning.Global.billing]
 * joins names: its own type, so an agreement is never compared with a name an ask shows.
 */
@JvmInline
value class Payees(val joined: String)

/**
 * One tap, and the jobs asked under it that no engine answered, which only another tap asks again. [onUnstored] is told
 * once it is [unstored], whoever ran the chapter under it.
 */
class Tap(private val onUnstored: () -> Unit = {}) {
    val unanswered: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Whether an answer paid for under it could be kept nowhere, as the phone is full: its chapter run again would pay
     * for the same answers, so it pays for no later run.
     */
    @Volatile
    var unstored = false
        set(value) {
            val first = value && !field
            field = value
            if (first) onUnstored()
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

    /** May ask a free engine, and a charging one only if [engines] holds it, by [tap] where a reader's own agreed. */
    class Agreed(val tap: Tap? = null, val engines: () -> Payees?) : Consent

    /** The consent of every caller of a part shared between runs, as [mayPayFor] reads them and [notKept] tells them. */
    class Shared(val notKept: () -> Unit, val mayPayFor: (TranslationEngine) -> Boolean) : Consent

    /** An answer paid for under this could be kept nowhere, so its taps pay for no other run ([Tap.unstored]). */
    fun unstored() = when (this) {
        KeptOnly -> Unit
        is Agreed -> tap?.unstored = true
        is Shared -> notKept()
    }

    /** Whether [engine] may be asked now: it costs nothing, or a tap agreed to pay it. */
    fun mayPay(engine: TranslationEngine) = when (this) {
        KeptOnly -> false
        is Agreed -> !engine.chargesPerUse || TranslationPlanning.covers(engines(), Payees(Spending.payee(engine)))
        is Shared -> mayPayFor(engine)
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
            return if (TranslationPlanning.covers(agreed(), now)) Agreed(ask?.tap, agreed) else KeptOnly
        }
    }
}
