package reikai.translate.page.replay

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import reikai.translate.engine.TranslationFailure
import reikai.translate.page.image.Box
import java.io.File

/**
 * Each public test page read by the current reader from a real model's recorded answers, then erased and lettered, and
 * held to what its reader would notice. The page, its lines and bubbles (the app's detectors') and the answers are
 * real; LaMa's art and shorter English are stood in for ([ReplayPage.lettered]). Set RK_ERASE_PARITY to run it, as the
 * parity tests; what it covers and how to record again: docs/dev/testing.md, "Replaying page readings".
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PageReplayTest(private val name: String) {

    @Test
    fun `what a reader would find missing, untranslated or lettered over is a known fault`() = runTest {
        val root = System.getenv("RK_ERASE_PARITY")?.let(::File)
        assumeTrue("RK_ERASE_PARITY is not a recorded folder", root?.isDirectory == true)
        // A folder without the page fails here rather than passing with nothing replayed
        val page = ReplayPage(File(root, name))
        val found = PageRecording.of(resource("$name.json"))

        faultsOf(page, found, texts.getValue(name)) shouldBe KNOWN_FAULTS[name].orEmpty()
    }

    private suspend fun faultsOf(page: ReplayPage, found: PageRecording, known: PageTexts): List<String> {
        val texts = known.read
        val blocks = page.blocks(found).map { it.box }
        // An overlaid page is read whole, its blocks never numbered
        val split = texts.filter { !found.overlaid && blocks.count { b -> b.shareIn(it.box) > MOSTLY } > 1 }
            .map { "${it.says}: split into more than one block" }
        val noted = page.noted()
        val regions = try {
            page.read(found, noted, ReplayedAnswers(noted, found.boxes, found.answers))
        } catch (e: NotRecorded) {
            return split + e.message!!
        } catch (e: TranslationFailure) {
            return split + "the page is not read: ${e.message}"
        }
        val lettered = page.lettered(found, regions)
        val english = lettered.lines + lettered.notes
        val written = (texts + known.other).map { it.box }
        return split +
            regions.filter { r ->
                val box = r.box.inPixels(page.raster.width, page.raster.height)
                r.lettering.isNotBlank() && written.none(box::overlaps)
            }.map { "\"${it.lettering}\" is lettered where nothing is written" } +
            texts.filter { text -> english.none { it.box.middleIn(text.box) } }.map { "${it.says}: no English" } +
            texts.filter { lettered.leftIn(it.box) > LEFT }.map { "${it.says}: left in the original" } +
            english.flatMapIndexed { i, a ->
                english.drop(i + 1).filter { a.box.within().overlaps(it.box.within()) }
                    .map { "\"${a.text}\" is lettered over \"${it.text}\"" }
            } +
            english.filter { it.box.heldTo(page.raster.bounds) != it.box }.map { "\"${it.text}\" runs off the page" }
    }

    private fun Box.middleIn(o: Box) = o.holds((left + right) / 2, (top + bottom) / 2)

    // One region's lines are set touching, and rounding can make that a pixel's overlap
    private fun Box.within() = Box(left + 1, top + 1, right - 1, bottom - 1)

    /** A page's balloons and captions, each to be [read] in English, and its [other] lettering, titles and sounds. */
    @Serializable
    private class PageTexts(val read: List<PageText>, val other: List<PageText>)

    /** A text on the page, by the words it opens with and the [box] round it, both taken by eye. */
    @Serializable
    private class PageText(val says: String, private val at: List<Int>) {
        val box get() = at.box()
    }

    companion object {
        private const val MOSTLY = 0.5

        // The share of a text's detected pixels still showing past which it reads as untranslated
        private const val LEFT = 0.1

        /** What is wrong on a page today, each with why: a fix takes its line out. */
        private val KNOWN_FAULTS = mapOf(
            // The balloon あれ？ is answered twice, in two boxes side by side that share nothing, so neither is seen to
            // repeat the other and each is lettered in the one balloon
            "over_ja_wtan_p1" to listOf("\"...Huh?\" is lettered over \"...Huh?\""),
            // The page read gives the balloon アレアレ and strokes on the girl beside it one invented text. Read alone the
            // balloon answers its own and the strokes nothing, so the strokes keep the invented text
            "raw_ja_shochan_p1" to
                listOf("\"Alerama, Kimisama, Kademasuda, Yoshi\" is lettered where nothing is written"),
            // The ogre's face, taken for text, is answered with the balloon beside it, misread another way
            "raw_ja_shochan_p2" to listOf("\"Oi, Dai! Shōchi tato ma!\" is lettered where nothing is written"),
            // A zigzag of annoyance read as laughter
            "raw_ko_meomil_p2" to listOf("\"Hahaha\" is lettered where nothing is written"),
            // A row of aeroplane windows read as a sound
            "raw_zh_mnd_p2" to listOf("\"Whoosh!\" is lettered where nothing is written"),
        )

        private val texts: Map<String, PageTexts> by lazy { Json.decodeFromString(resource("texts.json")) }

        private fun resource(file: String) =
            PageReplayTest::class.java.getResource("/page-replay/$file")!!.readText()

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun pages() = texts.keys.map { arrayOf(it) }
    }
}
