package reikai.data.local

import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.chapter.hiddenChapterKey
import reikai.domain.chapter.hiding
import reikai.domain.library.StoredType
import reikai.domain.local.MovedChapter
import reikai.domain.manga.MangaPreferences
import reikai.domain.novel.NovelPreferences
import reikai.novel.local.LocalNovelSource
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.source.local.LocalSource
import kotlin.time.Instant

/** A local chapter the user hid stays hidden at the address Organize files, a relink or an Undo moves it to. */
class MovedChapterCarryTest {

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `a hidden chapter stays hidden where a move takes it`(type: StoredType) = runTest {
        val preferences = EmittingPreferenceStore()
        val manga = MangaPreferences(preferences)
        val novels = NovelPreferences(preferences)
        val (hidden, source) = when (type) {
            StoredType.MANGA -> manga.hiddenChapters() to LocalSource.ID.toString()
            StoredType.NOVELS -> novels.hiddenChapters() to LocalNovelSource.ID
        }
        // Another source's chapter at the same address is a different chapter.
        val elsewhere = hiddenChapterKey("other", "Old/1")
        val before = Instant.fromEpochMilliseconds(5L)
        hidden.set(setOf(elsewhere).hiding(setOf(hiddenChapterKey(source, "Old/1")), before))

        MovedChapterCarry(mockk(), manga, novels).landed(type, listOf(moved("1"), moved("2")))

        hidden.get() shouldBe setOf(elsewhere).hiding(setOf(hiddenChapterKey(source, "New/1")), before)
    }

    private fun moved(file: String) = MovedChapter(1L, "Old", "Old/$file", 1L, "New", "New/$file")
}
