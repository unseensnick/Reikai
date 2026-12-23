package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** What either type's details page offers of translation, from the one setup both read. */
class DetailsTranslationSetupTest {

    @ParameterizedTest(name = "translation on {0}, an engine set up {1}: offered {2}")
    @CsvSource("false, false, nothing", "true, false, deleting", "true, true, translating")
    fun `a details page offers deleting while translation is on and translating once an engine is set up`(
        isOn: Boolean,
        hasEngine: Boolean,
        offered: String,
    ) {
        val chapters = DetailsTranslationSetup(isOn, hasEngine).chapters({}, {}, {})

        when (chapters?.translates) {
            null -> "nothing"
            false -> "deleting"
            true -> "translating"
        } shouldBe offered
    }
}
