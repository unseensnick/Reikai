package reikai.domain.category

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.domain.category.model.Category

/**
 * Pins the shared old-id -> name -> new-id translation PreferenceRestorer runs on both content types'
 * category-id settings. The silent-failure risk is dropping vs keeping an id: a category that came back
 * under the same name must survive with its fresh local id, and one that did not must be dropped rather
 * than left dangling.
 */
class TranslateCategoryIdTest {

    private val backupById = mapOf(
        "1" to BackedUpCategory("Reading", CategoryContentType.MANGA),
        "2" to BackedUpCategory("Plan to read", CategoryContentType.MANGA),
        "3" to BackedUpCategory("Plan to read", CategoryContentType.UNIVERSAL),
        "9" to BackedUpCategory("Gone", CategoryContentType.MANGA),
    )
    private val deviceByName = listOf(
        Category(id = 10, name = "Reading", order = 0, flags = 0, contentType = CategoryContentType.MANGA),
        Category(id = 20, name = "Plan to read", order = 1, flags = 0, contentType = CategoryContentType.MANGA),
        Category(id = 30, name = "Plan to read", order = 2, flags = 0, contentType = CategoryContentType.UNIVERSAL),
    ).groupBy { it.name }

    @ParameterizedTest(name = "{0}")
    @MethodSource("translations")
    fun `an id survives a restore only through a category name that came back`(case: String, id: String, new: String?) {
        translateCategoryId(id, backupById, deviceByName) shouldBe new
    }

    @Test
    fun `names each backup id by its category when every id is distinct`() {
        val reading = BackedUpCategory("Reading", CategoryContentType.MANGA)
        val done = BackedUpCategory("Completed", CategoryContentType.MANGA)

        backupCategoriesById(listOf(1L to reading, 2L to done)) shouldBe mapOf("1" to reading, "2" to done)
    }

    @Test
    fun `names no backup id when two categories share one, as a Yokai backup's all do`() {
        val reading = BackedUpCategory("Reading", CategoryContentType.MANGA)

        backupCategoriesById(listOf(0L to reading, 0L to reading)) shouldBe emptyMap()
    }

    private companion object {
        @JvmStatic
        fun translations() = listOf(
            Arguments.of("remapped through its name to the new local id", "2", "20"),
            Arguments.of("a universal category's id reaches the universal row of its name", "3", "30"),
            Arguments.of("dropped when its name did not come back", "9", null),
            Arguments.of("dropped when the backup has no such category", "7", null),
            Arguments.of("the Default category, 0 in every app that writes these backups, is kept", "0", "0"),
        )
    }
}
