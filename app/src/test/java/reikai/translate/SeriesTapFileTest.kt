package reikai.translate

import android.content.Context
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.library.StoredType
import java.io.File

/** A saved agreement to pay is read whole, as this build wrote it, or counts for nothing. */
class SeriesTapFileTest {

    @TempDir
    lateinit var dir: File

    // Any other folder of the context is unanswered, so a file a backup copies fails here
    private fun file() = SeriesTapFile(mockk<Context> { every { noBackupFilesDir } returns dir })

    private val tap =
        SeriesTap(
            StoredType.NOVELS,
            setOf("a", "b"),
            "Claude",
            4,
            counted = setOf("a/1", "a/2"),
            going = mapOf(2L to "a/2"),
        )

    @Test
    fun `what is saved is read again, from the folder no backup copies`() {
        file().save(listOf(tap))

        file().load() shouldBe listOf(tap)
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["cut short", "of another form", "naming no engine", "with a type it does not know"])
    fun `a file it cannot read as it wrote it agrees to nothing, and is deleted`(how: String) {
        file().save(listOf(tap))
        val saved = dir.listFiles()!!.single()
        val text = saved.readText()
        saved.writeText(
            when (how) {
                "cut short" -> text.dropLast(5)
                "of another form" -> text.replace("\"form\":1", "\"form\":2")
                "naming no engine" -> text.replace("\"payees\":\"Claude\",", "")
                else -> text.replace("NOVELS", "FILMS")
            }.also { check(it != text) },
        )

        file().load() shouldBe emptyList()
        dir.listFiles()!!.toList() shouldBe emptyList()
    }

    @Test
    fun `none left leaves no file`() {
        file().save(listOf(tap))

        file().save(emptyList()) shouldBe true
        dir.listFiles()!!.toList() shouldBe emptyList()
    }

    @Test
    fun `a file that cannot be written says so`() {
        dir.deleteRecursively()

        file().save(listOf(tap)) shouldBe false
    }
}
