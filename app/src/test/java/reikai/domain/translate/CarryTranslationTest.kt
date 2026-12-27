package reikai.domain.translate

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.SeriesTranslationSettings

/** A migrated or combined series keeps the glossary and translation settings the user gave the one it replaced. */
class CarryTranslationTest {

    private val glossary = FakeGlossaryRepository()
    private val settings = FakeEntryTranslationSettings()
    private val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { targetLanguage().set("en") }
    private val carry = CarryTranslation(glossary, settings, preferences)

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a series takes the other's glossary and settings, keeping its own and its chapters'`(
        type: StoredType,
    ) = runTest {
        glossary.put(type, 1, GlossaryTerm("레온", "Leon"))
        glossary.put(type, 2, GlossaryTerm("미라", "Mira"))
        settings.stored(type)[1] = EntryTranslationSettings(
            promptId = "polish",
            learnNames = false,
            epoch = "old",
            chapterEpochs = mapOf("/c" to "old"),
            groupFix = mapOf("g" to true),
            chapterFix = mapOf("/c" to true),
            pageKinds = "SPEECH",
        )
        settings.stored(type)[2] = EntryTranslationSettings(learnNames = true)

        carry.await(EntryId.of(type, 1), EntryId.of(type, 2))

        glossary.terms(type, 2).map { it.source }.sorted() shouldBe listOf("레온", "미라")
        settings.stored(type)[2] shouldBe
            EntryTranslationSettings(
                promptId = "polish",
                learnNames = true,
                groupFix = mapOf("g" to true),
                pageKinds = "SPEECH",
            )
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a series takes what every language learned, one from before that was kept as the one read in's`(
        type: StoredType,
    ) = runTest {
        glossary.stored[type to 1L] = listOf(
            GlossaryTerm("레온", "León", learned = true, language = "es"),
            GlossaryTerm("미라", "Mira", learned = true),
        )

        carry.await(EntryId.of(type, 1), EntryId.of(type, 2))

        glossary.terms(type, 2).associate { it.target to it.language } shouldBe mapOf("León" to "es", "Mira" to "en")
    }

    // Asked before a migration offers its notes option, which is what carries these
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `only a series with a glossary or settings of its own has anything to carry`(type: StoredType) = runTest {
        glossary.put(type, 1, GlossaryTerm("레온", "Leon"))
        settings.stored(type)[2] = EntryTranslationSettings(groupFix = mapOf("g" to true))
        settings.stored(type)[3] = EntryTranslationSettings(epoch = "e", chapterFix = mapOf("/c" to true))
        settings.stored(type)[4] = EntryTranslationSettings(chapterKeyedAs = mapOf("/c" to "/old"))

        carry.entriesWithAny(type, listOf(1, 2, 3, 4, 5)) shouldBe setOf(1L, 2L)
    }

    // So a reader open on the series translates again under the settings it took, as after a restore
    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a carry announces the series that took the settings to its readers`(type: StoredType) = runTest {
        settings.stored(type)[1] = EntryTranslationSettings(promptId = "polish")
        val announced = mutableListOf<EntryId>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            SeriesTranslationSettings(settings, FakeEpochFiles(), PassThroughTransactions).restored
                .collect { announced += it }
        }

        carry.await(EntryId.of(type, 1), EntryId.of(type, 2))

        announced shouldBe listOf(EntryId.of(type, 2))
    }
}
