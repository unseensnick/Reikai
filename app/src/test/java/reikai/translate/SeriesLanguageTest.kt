package reikai.translate

import eu.kanade.tachiyomi.source.Source
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.novel.local.LocalNovelLanguageRepository
import reikai.domain.novel.model.Novel
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.TranslationPreferences
import reikai.novel.local.LocalNovelSource
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.core.metadata.comicinfo.LOCAL_LANGUAGE_MEMO_KEY
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.source.local.LocalSource

/** The one rule a series' language is read by, for its chapters, its pages, a passage and its details alike. */
class SeriesLanguageTest {

    @ParameterizedTest(name = "{0}: own {1}, global {2}, local {3} in {4}, source {5}, text {6}: {7}")
    @CsvSource(
        nullValues = ["null"],
        value = [
            // The series' own language, then the global Translate from, Detect at either deferring to the entry
            "novel, ko, auto, false, null, ja, null, ko",
            "novel, null, zh, false, null, ja, null, zh",
            "novel, auto, zh, false, null, ja, null, ja",
            // A local entry's files name its language, since its source's is a placeholder
            "novel, null, auto, true, ja, other, null, ja",
            "manga, null, auto, true, en, other, null, en",
            // Text is identified only where nothing names a language
            "novel, null, auto, false, null, all, ko, ko",
            "novel, null, auto, false, null, ja, ko, ja",
            "manga, null, auto, true, null, other, ko, ko",
            "novel, null, auto, false, null, all, null, auto",
        ],
    )
    fun `a series' language comes from its settings, then its entry, then its text`(
        type: String,
        own: String?,
        global: String,
        local: Boolean,
        files: String?,
        source: String,
        identified: String?,
        expected: String,
    ) = runTest {
        val settings = FakeEntryTranslationSettings()
        val series = if (type == "manga") EntryId.Manga(1) else EntryId.Novel(1)
        own?.let { settings.setSourceLanguage(series.storedType, 1, it) }
        val manga = Manga.create().copy(
            id = 1,
            source = if (local) LocalSource.ID else 2,
            memo = JsonObject(files?.let { mapOf(LOCAL_LANGUAGE_MEMO_KEY to JsonPrimitive(it)) }.orEmpty()),
        )
        val novel = Novel.create().copy(id = 1, source = if (local) LocalNovelSource.ID else "src", url = "/n")
        val mangaSources = mockk<SourceManager>()
        coEvery { mangaSources.get(any()) } returns mockk<Source> { every { lang } returns source }
        val localNovelLanguages = mockk<LocalNovelLanguageRepository>()
        coEvery { localNovelLanguages.get("/n") } returns files
        val languages = SeriesLanguage(
            TranslationPreferences(EmittingPreferenceStore()).apply { sourceLanguage().set(global) },
            SeriesTranslationSettings(settings, FakeEpochFiles(), PassThroughTransactions),
            mockk { coEvery { getMangaByIds(listOf(1L)) } returns listOf(manga) },
            mockk { coEvery { getById(1L) } returns novel },
            mangaSources,
            mockk { coEvery { langOf(any()) } returns source },
            localNovelLanguages,
            { identified },
        )

        languages.of(series, "本文") shouldBe expected
    }
}
