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

/** One tap, and the jobs asked under it that no engine answered, which only another tap asks again. */
class Tap {
    val unanswered: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Whether an answer paid for under it could be kept nowhere, as the phone is full: its chapter run again would pay
     * for the same answers, so it pays for no later run.
     */
    @Volatile
    var unstored = false
}

/**
 * What a caller may spend, read live at each request so a charge that starts mid-run is refused rather than paid:
 * nothing beyond what is kept, or what a tap agreed to.
 */
sealed interface Consent {

    /** Shows what is kept and asks no engine. */
    data object KeptOnly : Consent

    /** May ask a free engine, and a charging one only if [engines] holds it, by [tap] where a reader's own agreed. */
    class Agreed(val tap: Tap? = null, val engines: () -> Payees?) : Consent

    /** The consent of every caller of a part shared between runs, as [mayPayFor] reads them. */
    class Shared(val mayPayFor: (TranslationEngine) -> Boolean) : Consent

    /** Whether [engine] may be asked now: it costs nothing, or a tap agreed to pay it. */
    fun mayPay(engine: TranslationEngine) = when (this) {
        KeptOnly -> false
        is Agreed -> !engine.chargesPerUse || TranslationPlanning.covers(engines(), Payees(Spending.payee(engine)))
        is Shared -> mayPayFor(engine)
    }

    companion object {
        /** Free engines only: nobody agreed to pay one that charges. */
        val FREE: Consent = Agreed { null }
    }
}
