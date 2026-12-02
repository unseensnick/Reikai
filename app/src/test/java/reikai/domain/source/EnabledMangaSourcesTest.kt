package reikai.domain.source

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.Source
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/** A manga source is on only with its language enabled and the source itself not turned off. */
class EnabledMangaSourcesTest {

    @ParameterizedTest(name = "language={0}, turnedOff={1}")
    @CsvSource("en, false, true", "ja, false, false", "en, true, false")
    fun `a source is enabled by its language and its own switch`(
        language: String,
        turnedOff: Boolean,
        enabled: Boolean,
    ) {
        val preferences = SourcePreferences(InMemoryPreferenceStore()).apply {
            enabledLanguages.set(setOf("en"))
            disabledSources.set(if (turnedOff) setOf("7") else emptySet())
        }
        val source = mockk<Source> {
            every { id } returns 7L
            every { lang } returns language
        }

        EnabledMangaSources(preferences).isEnabled(source) shouldBe enabled
    }
}
