package reikai.translate.page

import kotlinx.coroutines.withContext
import reikai.translate.SpendGate
import reikai.translate.engine.ReadsImages

/**
 * [engine] asked only through [gate], each answer kept in [answers]: every paid question about a page goes through
 * here, the whole-page read, each close-up and each check, so a pause or a chapter taken off the queue stops the
 * spending at the next request, a retry included, and what was paid for is not paid for again.
 */
internal class GatedImages(
    private val engine: ReadsImages,
    private val gate: SpendGate,
    private val answers: ImageAnswers,
) : ReadsImages by engine {

    override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String =
        askAboutImage(jpeg, prompt) { true }

    override suspend fun askAboutImage(jpeg: ByteArray, prompt: String, usable: (String) -> Boolean): String {
        gate.check()
        return answers.of(jpeg, prompt, usable) { withContext(gate) { engine.askAboutImage(jpeg, prompt) } }
    }
}
