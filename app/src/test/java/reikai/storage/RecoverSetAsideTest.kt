package reikai.storage

import com.hippo.unifile.UniFile
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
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
}
