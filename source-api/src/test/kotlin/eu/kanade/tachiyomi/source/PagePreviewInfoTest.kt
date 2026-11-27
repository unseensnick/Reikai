package eu.kanade.tachiyomi.source

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PagePreviewInfoTest {

    @Test
    fun `an extension can build a preview through the two-argument constructor`() {
        val constructor = PagePreviewInfo::class.java.getConstructor(Int::class.java, String::class.java)

        constructor.newInstance(3, "https://example.org/3.jpg").imageUrl shouldBe "https://example.org/3.jpg"
    }
}
