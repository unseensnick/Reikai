package reikai.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.data.chapter.ChapterFiles
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
class ChapterFilesOnSafTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `nested illustrations retain their exact names through a picked folder move and undo`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FakeSafProvider.install(context, tmp.root)
        val root = tmp.newFolder("downloads")
        val image = File(root, "old/images/one.jpeg")
        image.parentFile!!.mkdirs()
        image.writeText("bytes")
        val html = "<img src='images/one.jpeg'>"
        File(root, "old/body.html").writeText(html)
        fun disk() = ChapterFiles(context, FakeSafProvider.picked(context, root))
        val proof = disk().proof("old")

        disk().copy("old", "new", proof)
        disk().delete("old", proof)
        disk().read("new", proof, "images/one.jpeg").decodeToString() shouldBe "bytes"
        disk().read("new", proof, "body.html").decodeToString() shouldBe html
        disk().copy("new", "old", proof)
        disk().delete("new", proof)

        image.readText() shouldBe "bytes"
        root.walk().filter { it.isFile }.map { it.relativeTo(root).invariantSeparatorsPath }.toSet() shouldBe
            setOf("old/images/one.jpeg", "old/body.html")
    }

    /** A title keeps these characters in its folder name, and one that can't be checked can't be moved or linked. */
    @Test
    fun `names holding a full-width slash or an ellipsis can be checked and moved`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        FakeSafProvider.install(context, tmp.root)
        val root = tmp.newFolder("downloads")
        val title = File(root, "src/Fate／Zero…")
        title.mkdirs()
        File(title, "old").writeText("bytes")
        fun disk() = ChapterFiles(context, FakeSafProvider.picked(context, root))
        val proof = disk().proof("src/Fate／Zero…/old")

        disk().copy("src/Fate／Zero…/old", "src/Fate／Zero…/new", proof)

        File(title, "new").readText() shouldBe "bytes"
        shouldThrow<IOException> { disk().proof("src/../old") }
    }
}
