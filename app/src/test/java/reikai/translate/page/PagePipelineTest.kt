package reikai.translate.page

import ai.onnxruntime.OrtSession
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.translate.Stopped
import reikai.translate.page.free.Detection
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.model.PageModel

/** A batch of pages read on the phone's models and by an engine, each page's failure its own. */
class PagePipelineTest {

    private val phone = PhoneLock()

    private fun pipeline(budget: Long = Long.MAX_VALUE) =
        PagePipeline({ mockk() }, mockk(), mockk(), raw = true, RegionKind.entries.toSet(), phone, HeapShares(budget))

    // The detector as the tests see it: nothing found, the page's heights recorded
    private val detected = mutableListOf<Int>()
    private val detecting: (session: (PageModel) -> OrtSession) -> (Raster) -> Detection = {
        { page ->
            detected += page.height
            Detection(BooleanArray(page.width * page.height), emptyList(), emptyList())
        }
    }

    private class Reader(private val failing: Set<Int>) : DetectedReading {
        val read = mutableListOf<Int>()

        override suspend fun read(page: Raster, found: Detection): Checking {
            val index = page.width
            read += index
            if (index in failing) error("page $index failed")
            return Checking.done(PageRead(emptyList(), found.core))
        }
    }

    @ParameterizedTest(name = "the failure ends the batch {0}: read {1}, failed {2}")
    @CsvSource("false, 0|1|2, 1", "true, 0|1, 1|2")
    fun `a page whose read fails is its own, unless its failure ends the batch`(
        ends: Boolean,
        read: String,
        failed: String,
    ) = runTest {
        val reader = Reader(failing = setOf(1))

        // Each page's index is its width, so the reader can tell them apart
        val results = pipeline().read(reader, detecting, 3, { 1L }, { Raster(it, 1, IntArray(it)) }, phone.due()) {
            ends
        }

        reader.read shouldBe read.split('|').map(String::toInt)
        results.indices.filter { results[it].isFailure } shouldBe failed.split('|').map(String::toInt)
    }

    @Test
    fun `a page its detection says not to ask is its detected text alone, asked nothing`() = runTest {
        val reader = Reader(failing = emptySet())

        val results = pipeline().read(
            reader,
            detecting,
            3,
            { 1L },
            { Raster(it, 1, IntArray(it)) },
            phone.due(),
            asks = { i, _ -> i != 1 },
        ) { false }

        reader.read shouldBe listOf(0, 2)
        results[1].getOrThrow().regions shouldBe emptyList()
    }

    // A seam's band, read after the two pages it joins: neither could letter it once both their reads failed
    @ParameterizedTest(name = "pages failing {0}: band asked {1}")
    @CsvSource("0|1, false", "0, true", "'', true")
    fun `a band whose pages both failed is asked nothing`(failing: String, asked: Boolean) = runTest {
        val reader = Reader(failing = failing.split('|').filter(String::isNotEmpty).map(String::toInt).toSet())

        val results = pipeline().read(
            reader,
            detecting,
            3,
            { 1L },
            { Raster(it, 1, IntArray(it)) },
            phone.due(),
            needs = { mapOf(2 to listOf(0, 1))[it].orEmpty() },
        ) { false }

        (2 in reader.read) shouldBe asked
        results[2].isSuccess shouldBe asked
    }

    @Test
    fun `a tall strip is detected and read as overlapping tiles, each region kept once`() = runTest {
        val heights = mutableListOf<Int>()
        // Each tile read finds one region at its middle
        val reader = object : DetectedReading {
            override suspend fun read(page: Raster, found: Detection): Checking {
                heights += page.height
                val region = PageRegion(PageBox(0f, 0.45f, 1f, 0.55f), "原文", "", null)
                return Checking.done(PageRead(listOf(region), found.core))
            }
        }

        val read = pipeline().read(reader, detecting, 1, {
            1L
        }, { Raster(100, 500, IntArray(100 * 500)) }, phone.due()) {
            false
        }.single().getOrThrow()

        detected shouldBe listOf(175, 200, 225)
        heights shouldBe listOf(175, 200, 225)
        read.regions.size shouldBe 3
        read.core.size shouldBe 100 * 500
    }

    @Test
    fun `a batch's pages are all detected first, so their requests go out while a draw holds the phone`() = runTest {
        val pipeline = pipeline()
        val drawing = CompletableDeferred<Unit>()
        val asked = mutableListOf<Int>()
        val reader = object : DetectedReading {
            override suspend fun read(page: Raster, found: Detection): Checking {
                // The first request lets a draw take the phone, as the batch before is drawn
                if (asked.isEmpty()) launch { phone.draw(HeapShares(Long.MAX_VALUE), 0) { drawing.await() } }
                yield()
                asked += page.width
                return Checking.done(PageRead(emptyList(), found.core))
            }
        }

        val reading = launch {
            val _ = pipeline.read(reader, detecting, 3, { 1L }, { Raster(it + 1, 1, IntArray(it + 1)) }, phone.due()) {
                false
            }
        }
        runCurrent()
        val askedWhileDrawn = asked.toList()
        drawing.complete(Unit)
        reading.join()

        askedWhileDrawn shouldBe listOf(1, 2, 3)
    }

    @Test
    fun `a batch asks every page while their votes wait on a draw, and reads again only once the last is asked`() =
        runTest {
            val pipeline = pipeline()
            val drawing = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val reader = object : DetectedReading {
                override suspend fun read(page: Raster, found: Detection): Checking {
                    val i = page.width
                    // The first request lets a draw take the phone, as the batch before is drawn
                    if (i == 1) launch { phone.draw(HeapShares(Long.MAX_VALUE), 0) { drawing.await() } }
                    yield()
                    events += "ask $i"
                    return object : Checking {
                        override val read = PageRead(emptyList(), found.core)

                        override val votes = true

                        override fun vote(raster: Raster, check: () -> ReadingCheck?) {
                            events += "vote $i"
                        }

                        override suspend fun checked(raster: Raster): PageRead {
                            events += "again $i"
                            return read
                        }
                    }
                }
            }

            val reading = launch {
                val _ = pipeline.read(reader, detecting, 3, {
                    1L
                }, { Raster(it + 1, 1, IntArray(it + 1)) }, phone.due()) {
                    false
                }
            }
            runCurrent()
            val whileDrawn = events.toList()
            drawing.complete(Unit)
            reading.join()

            whileDrawn shouldBe listOf("ask 1", "ask 2", "ask 3")
            (events.indexOf("ask 3") < events.indexOf("again 1")) shouldBe true
            events.filter { it.startsWith("again") } shouldBe listOf("again 1", "again 2", "again 3")
            (1..3).map { events.indexOf("vote $it") < events.indexOf("again $it") } shouldBe listOf(true, true, true)
        }

    @Test
    fun `a page whose vote fails is its own failure, the batch's other pages read`() = runTest {
        val reader = object : DetectedReading {
            override suspend fun read(page: Raster, found: Detection): Checking {
                val i = page.width
                return object : Checking {
                    override val read = PageRead(emptyList(), found.core)

                    override val votes = true

                    override fun vote(raster: Raster, check: () -> ReadingCheck?) {
                        if (i == 2) error("vote failed")
                    }

                    override suspend fun checked(raster: Raster) = read
                }
            }
        }

        val results = pipeline().read(reader, detecting, 3, {
            1L
        }, { Raster(it + 1, 1, IntArray(it + 1)) }, phone.due()) {
            false
        }

        results.map { it.isFailure } shouldBe listOf(false, true, false)
    }

    @Test
    fun `a batch an engine's answer ended reads no page again, each read kept as first answered`() = runTest {
        val again = mutableListOf<Int>()
        val reader = object : DetectedReading {
            override suspend fun read(page: Raster, found: Detection): Checking {
                val i = page.width
                if (i == 2) error("quota")
                return object : Checking {
                    override val read = PageRead(emptyList(), found.core)

                    override val votes = false

                    override fun vote(raster: Raster, check: () -> ReadingCheck?) = Unit

                    override suspend fun checked(raster: Raster): PageRead {
                        again += i
                        return read
                    }
                }
            }
        }

        val results = pipeline().read(reader, detecting, 3, {
            1L
        }, { Raster(it + 1, 1, IntArray(it + 1)) }, phone.due()) {
            true
        }

        again shouldBe emptyList()
        results.map { it.isFailure } shouldBe listOf(false, true, true)
    }

    // A page read that waits on its engine, [request], then takes a step of its own on the phone
    private class Waiting(private val phone: PhoneLock, private val request: CompletableDeferred<Unit>) :
        DetectedReading, PageReading {
        override suspend fun read(page: Raster, found: Detection): Checking {
            request.await()
            phone.step { }
            return Checking.done(PageRead(emptyList(), found.core))
        }

        override suspend fun read(page: Raster): PageRead {
            request.await()
            return PageRead(emptyList(), BooleanArray(0))
        }
    }

    private val page: suspend (Int) -> Raster = { Raster(1, 1, IntArray(1)) }

    internal enum class Path {
        // An engine reader, its pages detected in one step and its requests made with the phone let go
        ENGINE {
            override suspend fun read(test: PagePipelineTest, request: CompletableDeferred<Unit>) {
                val pipeline = test.pipeline()
                val waiting = Waiting(test.phone, request)
                val _ = pipeline.read(waiting, test.detecting, 1, { 1L }, test.page, test.phone.due()) { false }
            }
        },

        // The phone's own reader, the batch in one step
        ON_PHONE {
            override suspend fun read(test: PagePipelineTest, request: CompletableDeferred<Unit>) {
                val pipeline = test.pipeline()
                val waiting = Waiting(test.phone, request)
                val _ = pipeline.readOnPhone({ waiting }, 1, { 1L }, test.page, test.phone.due()) { false }
            }
        }, ;

        abstract suspend fun read(test: PagePipelineTest, request: CompletableDeferred<Unit>)
    }

    @ParameterizedTest(name = "{0}: another step runs while the read waits on its engine {1}")
    @CsvSource("ENGINE, true", "ON_PHONE, false")
    internal fun `a read waiting on its engine holds the phone only when it reads on the phone alone`(
        path: Path,
        phoneFree: Boolean,
    ) = runTest {
        val request = CompletableDeferred<Unit>()
        val reading = launch { path.read(this@PagePipelineTest, request) }
        runCurrent()

        var stepped = false
        launch { phone.step { stepped = true } }
        runCurrent()
        val steppedDuringRequest = stepped
        request.complete(Unit)
        reading.join()

        steppedDuringRequest shouldBe phoneFree
    }

    @Test
    fun `a batch on the phone takes its heap first, so a read waiting beside it takes its next step and ends`() =
        runTest {
            // Room for one page's read at a time
            val pipeline = pipeline(budget = PagePipeline.readBytes(listOf(100L)) * 3 / 2)
            val request = CompletableDeferred<Unit>()
            val engineRead = launch {
                val _ = pipeline.read(Waiting(phone, request), detecting, 1, { 100L }, page, phone.due()) { false }
            }
            runCurrent()
            var phoneReadStarted = false
            val reader = object : PageReading {
                override suspend fun read(page: Raster): PageRead {
                    phoneReadStarted = true
                    return PageRead(emptyList(), BooleanArray(0))
                }
            }
            val phoneRead = launch {
                val _ = pipeline.readOnPhone({ reader }, 1, { 100L }, page, phone.due()) { false }
            }
            runCurrent()

            val startedBeside = phoneReadStarted
            request.complete(Unit)
            runCurrent()

            startedBeside shouldBe false
            engineRead.isCompleted shouldBe true
            phoneRead.isCompleted shouldBe true
        }

    @ParameterizedTest(name = "{0} pages of {1} x {2} read beside their draw on a 512 MB heap {3}")
    @CsvSource(
        // A raw chapter's pages, decoded at half size, as the A22 reads them
        "4, 1447, 2046, true",
        "1, 1600, 10000, false",
    )
    fun `a batch's read fits beside the draw of a batch like it on a small phone's heap, a long strip's does not`(
        count: Int,
        width: Int,
        height: Int,
        fits: Boolean,
    ) {
        val sizes = List(count) { width to height }
        // The heap less what MangaPageTranslator leaves the rest of the app
        val budget = 512L * 1024 * 1024 - 128L * 1024 * 1024

        val both = MangaPageTranslator.drawBytes(sizes) + PagePipeline.readBytes(sizes.map { (w, h) -> w.toLong() * h })

        (both <= budget) shouldBe fits
    }

    private class Session : AutoCloseable {
        var closed = false

        override fun close() {
            closed = true
        }
    }

    @Test
    fun `an Error while a reader opens its models closes the sessions it already opened`() = runTest {
        val detector = Session()

        val _ = shouldThrow<OutOfMemoryError> {
            PagePipeline.sessions({ if (it == PageModel.TEXT_DETECTOR) detector else throw OutOfMemoryError() }) {
                it(PageModel.TEXT_DETECTOR)
                it(PageModel.MANGA_OCR_ENCODER)
            }
        }

        detector.closed shouldBe true
    }

    @Test
    fun `a draw nobody wants by the time it takes the phone decodes no page`() = runTest {
        var decoded = false
        val page = PagePipeline.Drawing({
            decoded = true
            error("decoded")
        }, emptyList(), BooleanArray(0))

        val _ = shouldThrow<Stopped> { pipeline().draw({ false }, listOf(page), 0) }

        decoded shouldBe false
    }

    // A 1000 px square page whose one detected bubble is its top left 400 px
    @ParameterizedTest(name = "{0}")
    @CsvSource(
        delimiter = '|',
        textBlock = """
        read as speech, sound effects left out          | SPEECH | 0.1 | SFX    | false
        read as a sound effect, though in a bubble      | SFX    | 0.1 | SFX    | true
        read as a sign, signs left out                  | SIGN   | 0.7 | SIGN   | true
        no kind, in a bubble, speech left out           | NONE   | 0.1 | SPEECH | true
        no kind, in a bubble, sound effects left out    | NONE   | 0.1 | SFX    | false
        no kind (outside every block), on the art       | NONE   | 0.7 | SFX    | true
        no kind, on the art, speech left out            | NONE   | 0.7 | SPEECH | false
        nothing left out                                | NONE   | 0.7 | NONE   | false""",
    )
    fun `a region is left out by the kind its read gave, else by whether its middle is in a detected bubble`(
        case: String,
        kind: String,
        at: Float,
        unticked: String,
        leftOut: Boolean,
    ) {
        val region = PageRegion(
            PageBox(at, at, at + 0.1f, at + 0.1f),
            "ドン",
            "Boom",
            letterBox = null,
            kind = RegionKind.entries.firstOrNull { it.name == kind },
        )
        val kinds = RegionKind.entries.filter { it.name != unticked }.toSet()

        PagePipeline.isLeftOut(region, kinds, listOf(Box(0, 0, 400, 400)), 1000, 1000) shouldBe leftOut
    }

    @Test
    fun `a region left unanswered is left out though its kind is lettered`() {
        val region = PageRegion(PageBox(0.1f, 0.1f, 0.2f, 0.2f), "", "", letterBox = null, unread = true)

        PagePipeline.isLeftOut(region, RegionKind.entries.toSet(), emptyList(), 1000, 1000) shouldBe true
        val spot = region.copy(original = "口", unread = false, foundEmpty = true)
        PagePipeline.isLeftOut(spot, RegionKind.entries.toSet(), emptyList(), 1000, 1000) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource("CAPTION, true", "SPEECH, false", "NONE, false")
    fun `only a region the read answered as a caption is lettered in the caption font`(kind: String, caption: Boolean) {
        val region = PageRegion(
            PageBox(0.1f, 0.1f, 0.2f, 0.2f),
            "その夜",
            "That night",
            letterBox = null,
            kind = RegionKind.entries.firstOrNull { it.name == kind },
        )

        PagePipeline.eraseRegion(region, leftOut = false).caption shouldBe caption
    }

    @ParameterizedTest
    @CsvSource("true", "false")
    fun `the erase is told which text was left unread`(unread: Boolean) {
        val region = PageRegion(PageBox(0.1f, 0.1f, 0.2f, 0.2f), "", "", letterBox = null, unread = unread)

        PagePipeline.eraseRegion(region, leftOut = true).unread shouldBe unread
    }
}
