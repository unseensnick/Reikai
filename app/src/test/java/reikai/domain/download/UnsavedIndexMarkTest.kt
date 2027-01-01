package reikai.domain.download

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** What tells a start that the saved download index is older than the folders, both types' indexes alike. */
class UnsavedIndexMarkTest {

    @TempDir
    lateinit var cacheDir: File

    private val mark by lazy { UnsavedIndexMark(File(cacheDir, "mark")) }

    @Test
    fun `a change the app was killed before saving is marked at the next start`() {
        val _ = mark.changed()

        UnsavedIndexMark(File(cacheDir, "mark")).isSet shouldBe true
    }

    @Test
    fun `a saved change leaves no mark`() {
        mark.saved(mark.changed())

        mark.isSet shouldBe false
    }

    @Test
    fun `a save that a newer change overtook leaves that change marked`() {
        val older = mark.changed()
        val _ = mark.changed()

        mark.saved(older)

        mark.isSet shouldBe true
    }
}
