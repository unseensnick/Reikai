package reikai.domain.source

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference

class SourceLatestButtonPreferenceTest {

    @ParameterizedTest
    @CsvSource("true, HIDDEN", "false, TEXT")
    fun `an upgrade keeps what the old hide switch said`(wasHidden: Boolean, expected: SourceLatestButtonStyle) {
        val store = InMemoryPreferenceStore(
            sequenceOf(InMemoryPreference("reikai_hide_source_latest_button", wasHidden, false)),
        )

        ReikaiSourcePreferences(store).sourceLatestButton.get() shouldBe expected
    }
}
