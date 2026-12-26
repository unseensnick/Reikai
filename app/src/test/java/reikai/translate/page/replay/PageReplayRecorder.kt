@file:OptIn(EngineTransport::class)

package reikai.translate.page.replay

import io.kotest.matchers.collections.shouldNotBeEmpty
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.AiEngine
import reikai.translate.engine.AiPreset
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationHttp
import reikai.translate.page.ImageQuestions
import reikai.translate.page.free.BubbleDetector
import reikai.translate.page.free.TextDetector
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.model.PageModel
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Records what [PageReplayTest] replays, on this machine: each page's lines and bubbles by the app's own detectors, then
 * every answer a local model gives the reader, asked by the app's own engine. A tool, skipped unless RK_RECORD_READINGS
 * is set: how to run it is docs/dev/testing.md, "Replaying page readings".
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageReplayRecorder {

    @Test
    fun `record each page's detectors and answers`() = runTest(timeout = 3.hours) {
        val server = System.getenv("RK_RECORD_READINGS")
        assumeTrue("RK_RECORD_READINGS is no model server's address", server?.startsWith("http://127.0.0.1") == true)
        val pages = ReplayPage.folders(File(System.getenv("RK_ERASE_PARITY")))
        val models = File(System.getenv("RK_PAGE_DETECTORS"))

        pages.shouldNotBeEmpty()

        pages.forEach { folder ->
            val page = ReplayPage(folder)
            val found = detected(page.raster, models)
            val asked = Recorded(server!!)
            val blank = PageRecording(
                from = folder.name.split('_')[1],
                overlaid = folder.name.startsWith("over_"),
                model = MODEL,
                boxes = asked.engine.boxes,
                lettering = PageRecording.packed(found.core),
                bubbles = found.bubbles.map { it.listed() },
                onArt = found.onArt.map { it.listed() },
            )
            val noted = page.noted()
            page.read(blank, noted, asked.of(noted))
            File("src/test/resources/page-replay/${folder.name}.json")
                .writeText(blank.copy(answers = asked.answers).json())
            println("${folder.name}: ${found.bubbles.size} bubbles, ${asked.answers.size} answers")
        }
    }

    /** The app's engine for a server of the user's own, asked as the page reader asks it, each answer kept. */
    private class Recorded(server: String) {
        val answers = mutableListOf<RecordedAnswer>()
        val engine = AiEngine(
            TranslationHttp(OkHttpClient(), { Duration.ZERO }, timeout = { 10.minutes }),
            TranslationPreferences(EmittingPreferenceStore()).apply {
                aiPreset().set(AiPreset.CUSTOM.name)
                aiBaseUrl(AiPreset.CUSTOM.name).set(server)
                aiModel(AiPreset.CUSTOM.name).set(MODEL)
            },
        )

        fun of(page: NotedPage) = object : ImageQuestions {
            override val boxes get() = engine.boxes

            override suspend fun <T : Any> readAboutImage(jpeg: ByteArray, prompt: String, read: (String) -> T?): T? {
                val reply = try {
                    engine.askAboutImage(jpeg, prompt)
                } catch (e: TranslationFailure) {
                    if (!e.code.isUnreadable) throw AssertionError("The model server failed: ${e.message}", e)
                    null
                }
                answers += RecordedAnswer(page.partOf(jpeg), openingOf(prompt), wordingOf(prompt), reply)
                return reply?.let(read)
            }

            override fun whyUnanswered(jpeg: ByteArray, prompt: String) = unread()
        }
    }

    private class Found(
        val core: BooleanArray,
        val bubbles: List<Box>,
        val onArt: List<Box>,
    )

    // ONNX Runtime ships no library for this JVM's system with the app, so Python runs the models, on inputs and
    // answers the app's code makes and reads
    private fun detected(page: Raster, models: File): Found {
        val text = TextDetector({ input, w, h ->
            val (_, shape, values) = run(models, PageModel.TEXT_DETECTOR, listOf(floats("x", input, 1, 3, h, w)))
                .single()
            FloatArray(values.remaining() / 4) { values.getFloat() } to shape
        }, TextDetector.THRESHOLD)
        val core = text.detecting { emptyList() }(page).core
        val side = BubbleDetector.SIDE
        val size = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            .putLong(page.width.toLong()).putLong(page.height.toLong()).array()
        val (labels, corners, scores) = run(
            models,
            PageModel.BUBBLE_DETECTOR,
            listOf(
                floats("images", BubbleDetector.input(page), 1, 3, side, side),
                "orig_target_sizes.int64.1x2.in" to size,
            ),
        ).map { it.third }
        val kinds = LongArray(labels.remaining() / 8) { labels.getLong() }
        val boxes = FloatArray(corners.remaining() / 4) { corners.getFloat() }
        val sure = FloatArray(scores.remaining() / 4) { scores.getFloat() }
        fun of(kind: Long) = BubbleDetector.ofKind(kind, kinds, boxes, sure, page.width, page.height)
        return Found(core, of(BubbleDetector.BUBBLE), of(BubbleDetector.ON_ART))
    }

    private fun floats(name: String, values: FloatArray, vararg shape: Int): Pair<String, ByteArray> {
        val bytes = ByteBuffer.allocate(4 * values.size).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach(bytes::putFloat)
        return "$name.float32.${shape.joinToString("x")}.in" to bytes.array()
    }

    private fun run(
        models: File,
        model: PageModel,
        inputs: List<Pair<String, ByteArray>>,
    ): List<Triple<Int, LongArray, ByteBuffer>> {
        val file = File(models, model.fileName)
        val sha = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
        check(sha == model.sha256) { "$file is not the app's ${model.fileName}" }
        val folder = Files.createTempDirectory("page-detector").toFile()
        try {
            inputs.forEach { (name, bytes) -> File(folder, name).writeBytes(bytes) }
            val python = ProcessBuilder(
                "uv", "run", "--no-project", "--with", "onnxruntime", "--with", "numpy", "python",
                File("../scripts/run_page_detector.py").canonicalPath, file.path, folder.path,
            ).redirectErrorStream(true).start()
            val said = python.inputStream.bufferedReader().readText()
            check(python.waitFor() == 0) { said }
            return folder.listFiles { f -> f.name.endsWith(".out") }!!.map {
                val (n, _, shape) = it.name.split('.')
                Triple(
                    n.toInt(),
                    shape.split('x').map(String::toLong).toLongArray(),
                    ByteBuffer.wrap(it.readBytes()).order(ByteOrder.LITTLE_ENDIAN),
                )
            }.sortedBy { it.first }
        } finally {
            folder.deleteRecursively()
        }
    }

    private companion object {
        const val MODEL = "lmstudio-community/qwen3-vl-32b-instruct"
    }
}
