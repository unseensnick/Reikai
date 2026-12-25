@file:OptIn(EngineTransport::class)

package reikai.translate.page

import kotlinx.coroutines.withContext
import reikai.translate.SpendGate
import reikai.translate.Unusable
import reikai.translate.at
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult
import reikai.translate.ofImages

/**
 * Questions about a page's images as a reader asks them, each answer read by the asker's one rule ([readAboutImage]).
 * Every one goes through [GatedImages], [SecondReadings] over it included, so no reader holds an engine it could ask
 * past the gate, the cache and the claims.
 */
interface ImageQuestions {
    /** How the model in use gives a box on an image ([ReadsImages.boxes]). */
    val boxes: BoxStyle

    /**
     * The answer to [prompt] about [jpeg] as [read] makes it out, null where [read] makes nothing of it. Only an answer
     * [read] makes something of is kept for a later run, and the caller never sees the reply itself, so what is kept
     * and what is taken are one reading and cannot drift apart.
     */
    suspend fun <T : Any> readAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T?

    /** [readAboutImage] from an answer kept before alone, null where there is none: nothing is asked. */
    suspend fun <T : Any> keptAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? = null

    /** Why [readAboutImage] last gave null for the question: as its engine failed it, else as an answer unreadable. */
    fun whyUnanswered(jpeg: ByteArray, prompt: String): TranslationFailure
}

/**
 * [engine] asked only through [gate], each answer kept in [answers]: every paid question about a page goes through
 * here, the whole-page read, each close-up, each seam band and each check, so a pause or a chapter taken off the
 * queue stops the spending at the next request, a retry included, and what was paid for is not paid for again.
 */
internal class GatedImages(
    private val engine: ReadsImages,
    gate: SpendGate,
    private val answers: ImageAnswers,
) : ImageQuestions {
    private val gate = gate.with(gate.record.ofImages().at(answers.place))

    // What charges for its answers, as [ReadsImages] says nothing of
    private val charging = engine as? TranslationEngine

    override val boxes get() = engine.boxes

    override suspend fun <T : Any> readAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? {
        gate.check()
        return answers.of(jpeg, prompt, read, spent = ::spentOn) { key ->
            // Agreed to still, or no tap would be left to say what it had paid for
            charging?.let(gate::check)
            try {
                withContext(gate) { engine.askAboutImage(jpeg, prompt) }
                    .also { if (read(it) == null) unusable(key, Unusable(reply = it)) }
            } catch (e: TranslationFailure) {
                charging?.let { gate.failed(it, e.code) }
                if (e.code.isReply) unusable(key, Unusable(TranslationResult.Error(e.message.orEmpty(), e.code)))
                throw e
            } catch (e: IllegalArgumentException) {
                // A reply that is no answer of the engine's own form, paid for as any other
                val error = TranslationResult.Error(e.message.orEmpty(), TranslationResult.ErrorCode.BAD_ANSWER)
                unusable(key, Unusable(error))
                throw TranslationFailure(error.message, error.code)
            }
        }
    }

    private suspend fun unusable(key: String, came: Unusable) {
        charging?.let { gate.unusable(it, mapOf(key to came)) }
    }

    // The reply its tap paid for before is read as it was then, so a page ends the same however often it is run
    private fun spentOn(key: String) = charging?.let { gate.refusal(it, key) }?.let { before ->
        before.error?.let { throw TranslationFailure(it.message, it.code) }
        before.reply
    }

    override suspend fun <T : Any> keptAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?) =
        answers.kept(jpeg, prompt, read)

    override fun whyUnanswered(jpeg: ByteArray, prompt: String) = answers.whyUnanswered(jpeg, prompt)
}
