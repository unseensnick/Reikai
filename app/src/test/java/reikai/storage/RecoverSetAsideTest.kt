package reikai.storage

import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import java.io.File

/** What a replace killed between its two renames leaves, recovered as a folder is listed. */
class RecoverSetAsideTest {

    @TempDir
    lateinit var folder: File

    @BeforeEach
    fun stub() = stubUniFileStatics()

    @AfterEach
    fun unstub() = unstubUniFileStatics()

    // Each file holds its own name, so what holds a.json afterwards says which copy won
    @ParameterizedTest(name = "{0} -> {1}, a.json from {2}")
    @CsvSource(
        "a.json.old, a.json, a.json.old",
        "a.json|a.json.old, a.json, a.json",
        "a.json.old|a.json (2).old, a.json, a.json (2).old",
        "a.json.old|b.json, a.json|b.json, a.json.old",
    )
    fun `a file set aside goes back under a name nothing holds, and goes where its replacement does`(
        before: String,
        after: String,
        holds: String,
    ) {
        before.split('|').forEach { File(folder, it).writeText(it) }

        val listed = recoverSetAside(UniFile.fromFile(folder)!!.listFiles()!!.toList())

        (listed.mapNotNull { it.name }.sorted() to File(folder, "a.json").readText()) shouldBe
            (after.split('|') to holds)
    }

    // In a folder of the user's own files only an exact name is ours, and a stray "name.old" there may be theirs
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        "font.ttf.old, font.ttf",
        "font.ttf|font.ttf.old, font.ttf|font.ttf.old",
        "notes.txt.old, notes.txt.old",
    )
    fun `a set-aside file in a user's folder goes back only under its own free name, and none is deleted`(
        before: String,
        after: String,
    ) {
        before.split('|').forEach { File(folder, it).writeText(it) }

        val _ = recoverReplaced(UniFile.fromFile(folder)!!.listFiles()!!.toList()) { it.endsWith(".ttf") }

        folder.list()!!.sorted() shouldBe after.split('|')
    }

    // The cover a user set is theirs: one set aside comes back only where the folder holds no other
    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(
        "cover.jpg.old, cover.jpg, cover.jpg",
        "cover.png|cover.jpg.old, cover.png, cover.jpg.old|cover.png",
        "art.jpg.old, , art.jpg.old",
        "cover.txt.old, , cover.txt.old",
    )
    fun `a cover set aside comes back only to a folder with none`(before: String, cover: String?, after: String) {
        before.split('|').forEach { File(folder, it).writeBytes(PNG) }

        val found = UniFile.fromFile(folder)!!.listFiles()!!.toList().localCoverRecovering()

        (found?.name to folder.list()!!.sorted()) shouldBe (cover to after.split('|'))
    }

    @Test
    fun `a folder under an aside's name is no write's and stays`() {
        File(folder, "a.json.old").mkdir()

        val _ = recoverSetAside(UniFile.fromFile(folder)!!.listFiles()!!.toList())

        folder.list()!!.toList() shouldBe listOf("a.json.old")
    }

    private companion object {
        // The smallest picture header ImageUtil sniffs as one
        val PNG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }
}
