package reikai.domain.category

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.domain.category.model.Category

/** A restore binds a category by name, to a row of the type the backup recorded before any other of that name. */
class CategoryByNameTest {

    private fun row(id: Long, contentType: Long) =
        Category(id = id, name = "Reading", order = id, flags = 0, contentType = contentType)

    private fun rows(vararg rows: Category) = rows.toList().groupBy { it.name }

    @ParameterizedTest
    @ValueSource(longs = [CategoryContentType.MANGA, CategoryContentType.NOVEL, CategoryContentType.UNIVERSAL])
    fun `a name several rows share binds to the row of the type the backup recorded`(contentType: Long) {
        val device = rows(row(1, CategoryContentType.UNIVERSAL), row(2, contentType), row(3, CategoryContentType.MANGA))

        device.rowFor(BackedUpCategory("Reading", contentType))?.contentType shouldBe contentType
    }

    @ParameterizedTest
    @ValueSource(longs = [CategoryContentType.MANGA, CategoryContentType.NOVEL])
    fun `a name only a universal row has still binds to it`(contentType: Long) {
        rows(row(1, CategoryContentType.UNIVERSAL)).rowFor(BackedUpCategory("Reading", contentType))?.id shouldBe 1L
    }
}
