package reikai.translate

import reikai.translate.engine.TranslationEngine

/**
 * What a caller may spend, read live at each request so a charge that starts mid-run is refused rather than paid:
 * nothing beyond what is kept, or what a tap agreed to.
 */
sealed interface Consent {

    /** Shows what is kept and asks no engine. */
    data object KeptOnly : Consent

    /** May ask a free engine, and a charging one only if [engines] (named as `billing` names them) holds it. */
    class Agreed(val engines: () -> String?) : Consent

    /** The consent of every caller of a part shared between runs, as [mayPayFor] reads them. */
    class Shared(val mayPayFor: (TranslationEngine) -> Boolean) : Consent

    /** Whether [engine] may be asked now: it costs nothing, or a tap agreed to pay it. */
    fun mayPay(engine: TranslationEngine) = when (this) {
        KeptOnly -> false
        is Agreed -> !engine.chargesPerUse || TranslationPlanning.covers(engines(), engine.name)
        is Shared -> mayPayFor(engine)
    }

    companion object {
        /** Free engines only: nobody agreed to pay one that charges. */
        val FREE: Consent = Agreed { null }
    }
}
