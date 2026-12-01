package reikai.navigation

import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

/** A back stack saved by a build before the preview flag existed has to restore, not crash on a missing field. */
class ReaderReturnTest {

    @Test
    fun `a saved return without the preview flag decodes as not a preview`() {
        val saved = """{"novelId":3,"chapterId":7,"sourceScoped":true,"position":4200}"""

        Json.decodeFromString<ReaderReturn>(saved) shouldBe
            ReaderReturn(novelId = 3L, chapterId = 7L, sourceScoped = true, position = 4_200L, preview = false)
    }
}
