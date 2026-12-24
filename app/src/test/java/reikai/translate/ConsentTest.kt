@file:OptIn(EngineTransport::class)

package reikai.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.TranslationPlanning.Companion.BILLED_TOGETHER
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Spending
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest

class ConsentTest {

    private class Engine(override val chargesPerUse: Boolean) : TranslationEngine {
        override val id = 1L
        override val name = "Claude"
        override val requiresApiKey = false
        override val isOffline = false
        override val tags = TagHandling.NONE
        override suspend fun translate(request: TranslationRequest) = error("never asked")
    }

    // The engines agreed to when the engine is asked, each as its payee, joined as the payees join them; a shared job
    // answers for itself
    @ParameterizedTest(name = "{0} agreed to \"{1}\", the engine charges {2}: may pay {3}")
    @CsvSource(
        "kept, '', false, false",
        "kept, Claude, true, false",
        "agreed, '', false, true",
        "agreed, '', true, false",
        "agreed, Claude, true, true",
        "agreed, DeepL, true, false",
        "untapped, '', false, true",
        "untapped, Claude, true, false",
        "agreed, Claude + DeepL, true, true",
        "shared, Claude, true, true",
        "shared, '', true, false",
    )
    fun `a caller pays an engine only when it is free or agreed to now`(
        kind: String,
        agreed: String,
        charges: Boolean,
        mayPay: Boolean,
    ) {
        val engine = Engine(charges)
        val payees = mapOf("Claude" to Spending.payee(engine), "DeepL" to "DeepL")
        val engines = agreed.ifEmpty { null }
            ?.split(BILLED_TOGETHER)
            ?.joinToString(BILLED_TOGETHER, transform = payees::getValue)
            ?.let(::Payees)
        val consent = mapOf(
            "kept" to Consent.KeptOnly,
            "agreed" to Consent.Agreed(Tap()) { engines },
            "untapped" to Consent.Agreed { engines },
            "shared" to Consent.Shared(SpendGate({ true }) { engines != null }),
        ).getValue(kind)

        consent.mayPay(engine) shouldBe mayPay
    }

    // A chapter's name goes to the engine under the reader's own consent, not a shared part's
    @Test
    fun `an answer nothing could keep is told to the tap that paid for it`() {
        val tap = Tap()

        Consent.Agreed(tap) { null }.unstored()

        tap.unstored shouldBe true
    }
}
