package reikai.data.chapter

import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ChapterFilesDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule
    val sandbox = TemporaryFolder(context.cacheDir)

    private fun storage(root: File = sandbox.root) = ChapterFiles(context, checkNotNull(UniFile.fromFile(root)))

    private val page = ByteArray(131_071) { it.toByte() }

    @Test
    fun archiveCanResumeAfterPublicationAndMoveBackAfterRestart() = trial {
        val original = sandbox.newFile("old.cbz")
        ZipOutputStream(original.outputStream()).use {
            it.putNextEntry(ZipEntry("001.jpg"))
            it.write(page)
            it.closeEntry()
        }
        val proof = storage().proof("old.cbz")
        val output = sandbox.newFolder("copies").resolve("new.cbz")

        storage().copy("old.cbz", "copies/new.cbz", proof)
        storage().resume("old.cbz", "copies/new.cbz", proof)
        assertTrue(original.exists())
        ZipFile(output).use { zip ->
            zip.getInputStream(zip.getEntry("001.jpg")).use { assertArrayEquals(page, it.readBytes()) }
        }
        storage().delete("old.cbz", proof)
        assertFalse(original.exists())
        storage().copy("copies/new.cbz", "old.cbz", proof)
        storage().delete("copies/new.cbz", proof)
        assertFalse(output.exists())
        assertArrayEquals(original.readBytes(), storage().read("old.cbz", proof))
    }

    @Test
    fun nestedIllustrationsAndMarkersSurviveTheTransfer() = trial {
        val original = sandbox.newFolder("chapter")
        val html = "<html><img src='images/1.png'></html>"
        original.resolve("chapter.html").writeText(html)
        original.resolve(".nomedia").writeBytes(byteArrayOf())
        sandbox.newFolder("chapter", "images").resolve("1.png").writeBytes(page)
        val proof = storage().proof("chapter")

        storage().copy("chapter", "retained", proof)
        storage().delete("chapter", proof)
        assertFalse(original.exists())
        assertTrue(sandbox.root.resolve("retained/.nomedia").isFile)
        assertArrayEquals(page, storage().read("retained", proof, "images/1.png"))
        assertEquals(html, storage().read("retained", proof, "chapter.html").decodeToString())
        rejected { storage().read("retained", proof, "../outside") }
    }

    @Test
    fun chapterFolderCannotLoseOrRenameAPageWithTheSameBytes() = trial {
        val original = sandbox.newFolder("pages")
        val first = original.resolve("001.webp").apply { writeBytes(page) }
        original.resolve("002.webp").writeBytes(page)
        val proof = storage().proof("pages")
        storage().copy("pages", "saved", proof)

        assertTrue(first.renameTo(original.resolve("003.webp")))
        rejected { storage().delete("pages", proof) }
        assertTrue(original.resolve("002.webp").exists())
        assertArrayEquals(page, storage().read("saved", proof, "001.webp"))
    }

    @Test
    fun equalLengthEditsBlockOpeningCopyingAndDeleting() = trial {
        val chapter = sandbox.newFile("old.html").apply { writeText("first") }
        val proof = storage().proof("old.html")
        chapter.writeText("other")

        rejected { storage().read("old.html", proof) }
        rejected { storage().copy("old.html", "new.html", proof) }
        rejected { storage().delete("old.html", proof) }
        assertEquals("other", chapter.readText())
        assertFalse(sandbox.root.resolve("new.html").exists())
    }

    @Test
    fun anInterruptedCopyCannotBecomeACompletedChapterByName() = trial {
        val source = sandbox.newFile("a.html").apply { writeBytes(page) }
        val proof = storage().proof("a.html")
        val partial = sandbox.newFile("b.html").apply { writeBytes(page.copyOf(100)) }

        rejected { storage().resume("a.html", "b.html", proof) }
        rejected { storage().copy("a.html", "b.html", proof) }
        assertEquals(100L, partial.length())
        assertArrayEquals(page, source.readBytes())
    }

    @Test
    fun evenIdenticalContentsDoNotAuthorizeReplacingAnotherChapter() = trial {
        sandbox.newFile("one").writeBytes(page)
        val other = sandbox.newFile("two").apply { writeBytes(page) }
        val proof = storage().proof("one")
        rejected { storage().copy("one", "two", proof) }
        assertArrayEquals(page, other.readBytes())
    }

    @Test
    fun parallelTransfersPublishExactlyOneCopy() = trial {
        sandbox.newFile("one").writeBytes(page)
        val proof = storage().proof("one")
        val attempts = coroutineScope {
            listOf(storage(), storage()).map { files ->
                async { runCatching { files.copy("one", "two", proof) } }
            }.awaitAll()
        }
        assertEquals(1, attempts.count { it.isSuccess })
        assertEquals(1, attempts.count { it.exceptionOrNull() is IOException })
        assertArrayEquals(page, storage().read("two", proof))
    }

    @Test
    fun cancellationNeverRemovesTheOriginalOrPublishesPartialBytes() = trial {
        val source = sandbox.newFile("one").apply { writeBytes(page) }
        val proof = storage().proof("one")
        coroutineScope {
            val copying = async(start = CoroutineStart.UNDISPATCHED) { storage().copy("one", "two", proof) }
            copying.cancelAndJoin()
            assertTrue(copying.isCancelled)
        }
        assertArrayEquals(page, source.readBytes())
        assertFalse(sandbox.root.resolve("two").exists())
    }

    @Test
    fun ambiguousSpellingsAndOverlappingFoldersFailClosed() = trial {
        val folder = sandbox.newFolder("book")
        val chapter = folder.resolve("Case.html").apply { writeBytes(page) }
        val proof = storage().proof("book")
        rejected { storage().copy("book", "book/nested", proof) }
        rejected { storage().copy("book", "BOOK", proof) }
        folder.resolve("CASE.html").writeText("different")
        rejected { storage().proof("book/Case.html") }
        rejected { storage().delete("book", proof) }
        assertTrue(chapter.exists())
        assertEquals(ChapterFiles.pathKey("A/Å"), ChapterFiles.pathKey("a/A\u030a"))
    }

    @Test
    fun missingDirectoryAndParentTraversalCannotRedirectAWrite() = trial {
        val library = sandbox.newFolder("library")
        val outside = sandbox.newFile("outside").apply { writeBytes(page) }
        val disk = storage(library)
        library.resolve("one").writeBytes(page)
        val proof = disk.proof("one")

        rejected { disk.copy("one", "../outside", proof) }
        rejected { disk.copy("one", "missing/chapter", proof) }
        rejected { disk.delete(outside.absolutePath, proof) }
        val _ = Files.createSymbolicLink(library.resolve("link").toPath(), outside.toPath())
        rejected { disk.read("link", proof) }
        rejected { disk.delete("link", proof) }
        assertArrayEquals(page, outside.readBytes())
    }

    @Test
    fun onlyReservedScratchNamesAreExcluded() = trial {
        val legacy = ".reikai-01234567-89ab-4abc-8def-0123456789ab_tmp"
        assertTrue(ChapterFiles.isScratch(legacy))
        assertFalse(ChapterFiles.isScratch("ordinary_tmp"))
        assertFalse(ChapterFiles.isScratch(".reikai-copy_tmp"))
        assertFalse(ChapterFiles.isScratch(".reikai-stage-123_tmp"))
        assertFalse(ChapterFiles.isScratch("$legacy.cbz"))
        val old = sandbox.newFile(legacy).apply { writeBytes(page) }
        rejected { storage().proof(legacy) }
        val source = sandbox.newFile("source").apply { writeBytes(page) }
        val proof = storage().proof(source.name)
        storage().resume(source.name, "done", proof)
        assertArrayEquals(page, old.readBytes())
    }

    @Test
    fun interruptedNestedWriteRestartsOnlyFromMatchingBytes() = trial {
        val original = sandbox.newFolder("chapter", "images")
        original.resolve("1.png").writeBytes(page)
        original.resolve("2.png").writeBytes(page)
        val proof = storage().proof("chapter")
        val name = ChapterFiles.stageName("copy", proof)
        assertTrue(ChapterFiles.isScratch(name))
        val staging = sandbox.newFolder(name, "images")
        staging.resolve("1.png").writeBytes(page)
        val partial = staging.resolve("2.png").apply { writeBytes(page.copyOf(3500)) }
        rejected { storage().copy("chapter", "copy", proof) }
        assertEquals(3500L, partial.length())
        assertFalse(storage().present("copy"))

        storage().resume("chapter", "copy", proof)

        assertFalse(staging.exists())
        assertEquals(proof, storage().proof("copy"))
        assertEquals(proof, storage().proof("chapter"))
    }

    @Test
    fun changedBytesInTheWriteDirectorySurviveRestart() = trial {
        sandbox.newFile("a").writeBytes(page)
        val proof = storage().proof("a")
        val unexpected = sandbox.newFile(ChapterFiles.stageName("b", proof)).apply { writeText("other") }
        rejected { storage().resume("a", "b", proof) }
        assertEquals("other", unexpected.readText())
        assertFalse(storage().present("b"))
        assertEquals(proof, storage().proof("a"))
    }

    @Test
    fun rollbackAndRestartRestoreTheWholeQuarantineWithoutReplacingAnything() = trial {
        val original = sandbox.newFolder("chapter", "images")
        original.resolve("1.png").writeBytes(page)
        val proof = storage().proof("chapter")
        val removal = storage().retire("chapter", proof)
        assertFalse(original.exists())
        assertTrue(removal.restore())
        assertEquals(proof, storage().proof("chapter"))

        val _ = storage().retire("chapter", proof)
        val other = sandbox.newFile("chapter").apply { writeText("new download") }
        rejected { storage().restoreRetired("chapter", proof) }
        assertEquals("new download", other.readText())
        assertTrue(other.renameTo(sandbox.root.resolve("other")))
        assertTrue(storage().restoreRetired("chapter", proof))
        assertFalse(storage().restoreRetired("chapter", proof))
        assertArrayEquals(page, original.resolve("1.png").readBytes())
    }

    @Test
    fun interruptedRetirementUsesTheDestinationManifestForRemainingFiles() = trial {
        val original = sandbox.newFolder("chapter", "images")
        original.resolve("1.png").writeBytes(page)
        original.resolve("2.png").writeBytes(page)
        val proof = storage().proof("chapter")
        storage().copy("chapter", "saved", proof)
        val _ = storage().retire("chapter", proof)
        val retired = checkNotNull(sandbox.root.listFiles()).single { ChapterFiles.isScratch(it.name) }
        assertTrue(retired.resolve("images/1.png").delete())
        assertFalse(storage().present("chapter"))
        rejected { storage().restoreRetired("chapter", proof) }
        val extra = retired.resolve("images/other").apply { writeText("external") }
        rejected { storage().finishRetired("chapter", proof, "saved") }
        assertEquals("external", extra.readText())
        assertArrayEquals(page, retired.resolve("images/2.png").readBytes())
        assertTrue(extra.renameTo(sandbox.root.resolve("other")))

        storage().finishRetired("chapter", proof, "saved")
        storage().finishRetired("chapter", proof, "saved")

        assertFalse(retired.exists())
        assertEquals(proof, storage().proof("saved"))
        assertFalse(storage().present("chapter"))
    }

    @Test
    fun aChangedDestinationCannotAuthorizeFinishingAnInterruptedRetirement() = trial {
        sandbox.newFile("first").writeBytes(page)
        val proof = storage().proof("first")
        storage().copy("first", "saved", proof)
        val _ = storage().retire("first", proof)
        sandbox.root.resolve("saved").writeText("changed")
        rejected { storage().finishRetired("first", proof, "saved") }
        assertTrue(storage().restoreRetired("first", proof))
        assertArrayEquals(page, storage().read("first", proof))
    }

    private suspend fun rejected(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected refusal, got $failure", failure is IOException)
    }

    private fun trial(block: suspend () -> Unit) = runBlocking {
        withTimeout(60_000) { block() }
    }
}
