@file:OptIn(EngineTransport::class)

package reikai.translate.page

import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationResult

/** [this] asked straight, as a reader's own tests ask it: nothing gated, kept or claimed. */
internal fun ReadsImages.questions(): ImageQuestions = object : ImageQuestions {
    override val boxes get() = this@questions.boxes

    override suspend fun <T : Any> readAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? =
        read(askAboutImage(jpeg, prompt))

    override fun whyUnanswered(jpeg: ByteArray, prompt: String) =
        TranslationFailure("Not answered", TranslationResult.ErrorCode.BAD_ANSWER)
}
