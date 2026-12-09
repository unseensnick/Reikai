package reikai.translate.page

import reikai.translate.Stopped
import reikai.translate.engine.ReadsImages

/**
 * [engine] asked only while [wanted]: every paid question about a page goes through here, the whole-page read, each
 * close-up and each check, so a pause or a chapter taken off the queue stops the spending at the next request.
 */
internal class GatedImages(private val engine: ReadsImages, private val wanted: () -> Boolean) : ReadsImages by engine {

    override suspend fun askAboutImage(jpeg: ByteArray, prompt: String): String {
        if (!wanted()) throw Stopped()
        return engine.askAboutImage(jpeg, prompt)
    }
}
