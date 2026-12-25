package reikai.translate

import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult
import java.util.concurrent.ConcurrentHashMap

/**
 * What a question an engine that charges was paid for came to with no usable answer: its [error], null for one left
 * out, blank or refused as no translation, and its [reply] where an asker reads something off one it cannot use.
 */
data class Unusable(val error: TranslationResult.Error? = null, val reply: String? = null)

/**
 * What an engine that charges was paid for to no use, read before each paid request. A [Tap] remembers it, and its
 * chapter past the tap ([SpentAnswers]), so nothing is paid for again whichever run or screen asks, until a later tap. Work shared by several
 * callers asks while one of them agreed to the engine under a tap that still allows it, and what it comes to counts for
 * every tap the work was done for ([SharedRecord]). A consent with no tap pays no engine that charges, so it remembers
 * nothing ([None]).
 */
interface TapRecord {
    /** The taps that remember it, each once however many callers came under it, so no answer counts twice for one. */
    val taps: Set<Tap>

    /**
     * Why [engine] is not sent [question] again, by the key its answer is kept under, or anything at all where null;
     * null where it may be. [text] false is a question about an image, which an engine one tap stopped for its text
     * answers still takes.
     */
    fun refusal(engine: TranslationEngine, question: String? = null, text: Boolean = true): Unusable?

    /** [engine] was paid for [questions], each to no use; [text] false for questions about images, as in [refusal]. */
    suspend fun unusable(engine: TranslationEngine, questions: Map<String, Unusable>, text: Boolean = true)

    /** A text answer of [engine]'s was cut off before its last line, which counts towards its stop. */
    fun cutOff(engine: TranslationEngine)

    /** A text answer of [engine]'s gave all it was asked for. */
    fun whole(engine: TranslationEngine)

    data object None : TapRecord {
        override val taps = emptySet<Tap>()
        override fun refusal(engine: TranslationEngine, question: String?, text: Boolean) = null
        override suspend fun unusable(engine: TranslationEngine, questions: Map<String, Unusable>, text: Boolean) = Unit
        override fun cutOff(engine: TranslationEngine) = Unit
        override fun whole(engine: TranslationEngine) = Unit
    }
}

// Extensions, as a member would be delegated too, and one wrapper over another would drop the first

/** This for a side request, a cramped line or a chapter's name: short, so a whole answer says nothing of the text. */
fun TapRecord.ofSideRequests(): TapRecord = object : TapRecord by this {
    override fun whole(engine: TranslationEngine) = Unit
}

/** This for questions about images. */
fun TapRecord.ofImages(): TapRecord = object : TapRecord by this {
    override fun refusal(engine: TranslationEngine, question: String?, text: Boolean) =
        this@ofImages.refusal(engine, question, text = false)

    override suspend fun unusable(engine: TranslationEngine, questions: Map<String, Unusable>, text: Boolean) =
        this@ofImages.unusable(engine, questions, text = false)
}

/** This for what is asked at [place], a chapter or one part of it: asked elsewhere, it is another question. */
fun TapRecord.at(place: String): TapRecord = object : TapRecord by this {
    override fun refusal(engine: TranslationEngine, question: String?, text: Boolean) =
        this@at.refusal(engine, question?.let(::placed), text)

    override suspend fun unusable(engine: TranslationEngine, questions: Map<String, Unusable>, text: Boolean) =
        this@at.unusable(engine, questions.mapKeys { placed(it.key) }, text)

    private fun placed(question: String) = "$place$PLACE_END$question"
}

/** The chapter's place [TapRecord.at] put before [question], without the part's own. */
internal fun placeOf(question: String) = question.substringBefore(PLACE_END).substringBefore('|')

private const val PLACE_END = '\u0000'

/**
 * The [TapRecord] of work done for several callers: [callers] are those there now, [consents] every one it was done
 * for, one that left while its answer was out included.
 */
class SharedRecord(
    private val callers: () -> Collection<TranslationCaller>,
    private val consents: () -> Collection<Consent>,
) : TapRecord {
    private data class Question(val engine: TranslationEngine, val key: String?, val text: Boolean)

    // What it went without: answered to no use, or refused as its callers' taps had been before
    private val without: MutableSet<Question> = ConcurrentHashMap.newKeySet()

    override val taps get() = consents().flatMapTo(mutableSetOf()) { it.record.taps }

    // Nobody left to pay is no refusal: the gate says so itself
    override fun refusal(engine: TranslationEngine, question: String?, text: Boolean): Unusable? {
        val refusals = callers().filter { it.mayPay(engine) }.map { it.consent.record.refusal(engine, question, text) }
        return refusals.firstOrNull()?.takeIf { null !in refusals }
            ?.also { without += Question(engine, question, text) }
    }

    // Through every record between it and the taps, so each knows what its work went without
    override suspend fun unusable(engine: TranslationEngine, questions: Map<String, Unusable>, text: Boolean) {
        without += questions.keys.map { Question(engine, it, text) }
        consents().forEach { it.record.unusable(engine, questions, text) }
    }

    override fun cutOff(engine: TranslationEngine) = taps.forEach { it.cutOff(engine) }

    override fun whole(engine: TranslationEngine) = taps.forEach { it.whole(engine) }

    /** Whether [caller] may still ask something this work went without, as one that tapped after it was answered may. */
    fun leaves(caller: TranslationCaller) = without.any { (engine, question, text) ->
        caller.mayPay(engine) && caller.consent.record.refusal(engine, question, text) == null
    }
}
