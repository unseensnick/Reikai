package reikai.translate

import reikai.translate.engine.TranslationEngine

/**
 * What an engine that charges was paid for and cut off at its cap, read before each paid request. A [Tap] remembers it,
 * so nothing cut off is paid for again under that tap, whichever run or screen asks: only another tap asks again. Work
 * shared by several callers asks while one of them agreed to the engine under a tap that still allows it, and what is
 * cut off counts for every tap the work was done for ([SharedCutOffs]). A consent with no tap pays no engine that
 * charges, so it remembers nothing ([None]).
 */
interface CutOffs {
    /** The taps that remember it, each once however many callers came under it, so no answer counts twice for one. */
    val taps: Set<Tap>

    /**
     * Whether [engine] may be sent [question], by the key its answer is kept under, or anything at all where null.
     * [text] false is a question about an image, which an engine stopped for its text answers still takes.
     */
    fun mayAsk(engine: TranslationEngine, question: String? = null, text: Boolean = true): Boolean

    /** An answer of [engine]'s was cut off before it reached [questions]; a [text] one counts towards its stop. */
    fun cutOff(engine: TranslationEngine, questions: Collection<String>, text: Boolean = true)

    /** A text answer of [engine]'s gave all it was asked for. */
    fun whole(engine: TranslationEngine)

    /** This for a side request, a cramped line or a chapter's name: short, so a whole answer says nothing of the text. */
    fun ofSideRequests(): CutOffs = object : CutOffs by this {
        override fun whole(engine: TranslationEngine) = Unit
    }

    /** This for questions about images. */
    fun ofImages(): CutOffs = object : CutOffs by this {
        override fun mayAsk(engine: TranslationEngine, question: String?, text: Boolean) =
            this@CutOffs.mayAsk(engine, question, text = false)

        override fun cutOff(engine: TranslationEngine, questions: Collection<String>, text: Boolean) =
            this@CutOffs.cutOff(engine, questions, text = false)
    }

    data object None : CutOffs {
        override val taps = emptySet<Tap>()
        override fun mayAsk(engine: TranslationEngine, question: String?, text: Boolean) = true
        override fun cutOff(engine: TranslationEngine, questions: Collection<String>, text: Boolean) = Unit
        override fun whole(engine: TranslationEngine) = Unit
    }
}

/**
 * The [CutOffs] of work done for several callers: [callers] are those there now, [consents] every one it was done for,
 * one that left while its answer was out included. [refused] is told each time none of them allows a question.
 */
class SharedCutOffs(
    private val callers: () -> Collection<TranslationCaller>,
    private val consents: () -> Collection<Consent>,
    private val refused: () -> Unit = {},
) : CutOffs {
    override val taps get() = consents().flatMapTo(mutableSetOf()) { it.cutOffs.taps }

    override fun mayAsk(engine: TranslationEngine, question: String?, text: Boolean) =
        callers().any { it.mayPay(engine) && it.consent.cutOffs.mayAsk(engine, question, text) }
            .also { if (!it) refused() }

    override fun cutOff(engine: TranslationEngine, questions: Collection<String>, text: Boolean) =
        taps.forEach { it.cutOff(engine, questions, text) }

    override fun whole(engine: TranslationEngine) = taps.forEach { it.whole(engine) }
}
