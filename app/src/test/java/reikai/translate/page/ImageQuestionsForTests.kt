@file:OptIn(EngineTransport::class)

package reikai.translate.page

import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages

/** [this] asked straight, as a reader's own tests ask it: nothing gated, kept or claimed. */
internal fun ReadsImages.questions(): ImageQuestions = object : ImageQuestions {
    override val boxes get() = this@questions.boxes

    override suspend fun <T : Any> readAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? =
        read(askAboutImage(jpeg, prompt))
}
