package reikai.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.data.chapter.ChapterFiles
import java.io.File

@RunWith(RobolectricTestRunner::class)
class ChapterFilesOnSafTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `nested illustrations retain their exact names through a picked folder move and undo`() = runBlocking<Unit> {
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
}
