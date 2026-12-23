package reikai.presentation.translate

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.library.StoredType
import reikai.translate.TranslationPlanning.PageReaderSetup

/** Which of Settings, Translation's rows show, from what Show leaves in and what the setup decides. */
class TranslationRowsShownTest {

    // A download note shows where a type Show leaves in would charge; the manga page rows wherever manga shows, a
    // manga switched on by hand using them with the type's default off
    @ParameterizedTest(name = "novels {0}, manga {1}, engine reader {2}, charging {3}: {4}")
    @CsvSource(
        "true, false, false, MANGA, 'paged=false bubbles=false note=false'",
        "true, false, false, NOVELS, 'paged=false bubbles=false note=true'",
        "false, true, false, MANGA, 'paged=true bubbles=false note=true'",
        "false, true, true, none, 'paged=true bubbles=true note=false'",
        "false, true, false, NOVELS, 'paged=true bubbles=false note=false'",
        "true, false, true, none, 'paged=false bubbles=false note=false'",
        "true, true, false, none, 'paged=true bubbles=false note=false'",
    )
    fun `rows show by what Show leaves in, and downloads note a type's own charge`(
        novels: Boolean,
        manga: Boolean,
        engineReader: Boolean,
        charging: String,
        shown: String,
    ) {
        val facts = TranslationSetupFacts(
            downloadsCharge = StoredType.entries.associateWith { it.name == charging },
            pageReader = mapOf(
                true to mockk<PageReaderSetup.Engine>(),
                false to PageReaderSetup.Phone,
            ).getValue(engineReader),
        )

        val rows = translationRowsShown(novels, manga, facts)

        "paged=${rows.pageGroup} bubbles=${rows.pageBubbles} note=${rows.downloadsNote}" shouldBe shown
    }
}
