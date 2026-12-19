package reikai.translate.page.erase

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import reikai.translate.page.PagePipeline
import reikai.translate.page.PageRecord
import reikai.translate.page.StripTiles
import reikai.translate.page.image.Box
import reikai.translate.page.image.Raster
import reikai.translate.page.image.TextAxis
import java.io.File
import javax.imageio.ImageIO

/**
 * A raw strip slice the phone read, with its kept read record: a vertical move name drawn into the art, read as a sign
 * whose box covers only its top characters, and a short region beside it whose text the erase finds on that column.
 * Not committed (the page is copyrighted): set RK_MURIM_PAGES to the folder holding `slice_48`, or it is skipped.
 */
class DrawnColumnPageTest {

    private val root = System.getenv("RK_MURIM_PAGES")?.let(::File)

    @Test
    fun `a sign's whole detected column stays as drawn, and a region finding its text there is not lettered`() {
        val page = root?.let { File(it, "slice_48") }
        assumeTrue(page?.isDirectory == true, "RK_MURIM_PAGES holds no slice_48")
        val image = ImageIO.read(File(page, "page.jpg"))
        val raster =
            Raster(image.width, image.height, image.getRGB(0, 0, image.width, image.height, null, 0, image.width))
        val read = PageRecord.decode(File(page, "read.json").readBytes(), raster.width, raster.height)!!
        // Drawn as the phone draws a strip, tile by tile; the bubble detector does not run on the JVM
        val tile = StripTiles.split(raster, read.regions, read.core).single { t -> t.regions.any { it.drawing } }
        val width = tile.raster.width
        val gray = tile.raster.gray()

        val result = PageErase(
            gray,
            tile.core,
            width,
            tile.raster.height,
            raw = true,
            shapes = BubbleShapes(gray, tile.core, width, tile.raster.height, emptyList(), emptyList()),
        )
            .run(tile.regions.map { PagePipeline.eraseRegion(it, leftOut = false) })

        // The column's detected line in the tile, 金 to 功; the sign's box covers its top 115 of 206 rows
        val column = Box(279, 343, 328, 549)
        val erased = (column.top until column.bottom).sumOf { y ->
            (column.left until column.right).count { x -> result.erase[y * width + x] }
        }
        erased shouldBe 0
        result.letters.none { it.lettering == "Huff..." } shouldBe true
        // Its note runs along it: the detected column leans five or six degrees off upright, its foot to the right
        val axis = TextAxis.of(result.drawn.single().ink, width)!!
        axis.down shouldBe true
        axis.angle shouldBe (84.5 plusOrMinus 2.0)
    }
}
