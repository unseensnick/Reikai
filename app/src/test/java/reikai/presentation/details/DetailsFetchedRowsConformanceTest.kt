package reikai.presentation.details

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.ui.manga.mangaDetailsModel
import eu.kanade.tachiyomi.ui.manga.seedManga
import exh.debug.DebugToggles
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import mihon.domain.source.interactor.UpdateMangaFromRemote
import mihon.domain.source.models.RemoteMangaUpdate
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.library.TagAliases
import reikai.domain.novel.model.NovelChapterFlags
import reikai.novel.host.ChapterItem
import reikai.novel.host.SourceNovel
import reikai.presentation.reader.NovelReaderViewModelHarness
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.TriState
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.chapter.service.ChapterRecognition
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import java.io.IOException

/**
 * A details page says it is loading until its list holds what the fetch stored, for both types: a Translate tapped
 * meanwhile waits for that, and would ask about no names if the page said it was done before its rows came.
 */
class DetailsFetchedRowsConformanceTest {

    interface Probe {
        /** Opens a series with no chapters stored, its fetch bringing [names] (null for one that fails). */
        suspend fun fetched(
            scope: TestScope,
            names: List<String>?,
            isByNumber: Boolean = false,
        ): List<EntryDetailsScreenState.Loaded>
    }

    @BeforeEach
    fun setUp() {
        virtualDispatchers(UnconfinedTestDispatcher())
        mockkStatic("eu.kanade.domain.manga.model.MangaKt")
        every { any<Manga>().downloadedFilter(any()) } returns TriState.DISABLED
        mockkObject(DebugToggles.ENABLE_EXH_ROOT_REDIRECT)
        every { DebugToggles.ENABLE_EXH_ROOT_REDIRECT.enabled } returns DebugToggles.ENABLE_EXH_ROOT_REDIRECT.default
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        resetVirtualDispatchers()
    }

    @ParameterizedTest(name = "{0}, fetched {1}")
    @MethodSource("fetches")
    fun `the first state after a fetch holds what it stored`(probe: Probe, names: List<String>?) = runTest {
        val states = probe.fetched(this, names)

        states.first().toTranslate().isLoading shouldBe true
        states.first { !it.toTranslate().isLoading }.toTranslate().rows.size shouldBe names.orEmpty().size
    }

    @ParameterizedTest(name = "{0}, {1}: {2} offered")
    @MethodSource("titles")
    fun `a list shown by number offers only the name of a chapter without one`(
        probe: Probe,
        name: String,
        offered: Int,
    ) = runTest {
        val shown = probe.fetched(this, listOf(name), isByNumber = true).last()

        shown.toTranslate().rows.size shouldBe offered
    }

    // Manga sources have no pages of chapters
    @Test
    fun `the first state after a novel's page of chapters is fetched holds them`() = runTest {
        NovelReaderViewModelHarness.create(testScheduler).use { harness ->
            val source = harness.source("alpha")
            val release = CompletableDeferred<Unit>()
            source.pageHeld = release
            source.pageChapters["2"] = listOf(ChapterItem("Two", "/2"))
            val novel = harness.novel(source, totalPages = 2)
            harness.chapter(novel, 1.0, page = "1")
            val model = harness.openDetails(novel)
            val behavior =
                NovelEntryAdapter(model, mockk(relaxed = true), noDuplicateMarking(), noVolumePicking(), ALIASES)

            val states = behavior.statesUntilLoaded(starts = { model.selectPage(1) }) { release.complete(Unit) }

            states.last().toTranslate().rows.size shouldBe 1
        }
    }

    companion object {
        private val ALIASES = MutableStateFlow(TagAliases.NONE)

        @JvmStatic
        fun probes() = listOf(MangaProbe(), NovelProbe())

        @JvmStatic
        fun titles() = probes().flatMap { listOf(arrayOf(it, "Chapter 1", 0), arrayOf(it, "Prologue", 1)) }

        @JvmStatic
        fun fetches() = probes().flatMap { probe ->
            listOf(listOf("One", "Two"), emptyList(), null).map { arrayOf(probe, it) }
        }

        private fun numberOf(name: String) = ChapterRecognition.parseChapterNumber("Title", name)

        /** The states from the first that loads, once [starts] is called, to the first after it that does not. */
        private suspend fun EntryDetailsBehavior.statesUntilLoaded(
            starts: () -> Unit = {},
            release: () -> Unit,
        ): List<EntryDetailsScreenState.Loaded> {
            val states = mutableListOf<EntryDetailsScreenState.Loaded>()
            withTimeout(30_000) {
                state.filterIsInstance<EntryDetailsScreenState.Loaded>()
                    .onEach { if (states.isEmpty() && !it.toTranslate().isLoading) starts() }
                    .first { now ->
                        val isLoading = now.toTranslate().isLoading
                        if (isLoading && states.isEmpty()) release()
                        if (isLoading || states.isNotEmpty()) states += now
                        !isLoading && states.isNotEmpty()
                    }
            }
            return states
        }
    }

    class MangaProbe : Probe {
        override fun toString() = "manga"

        override suspend fun fetched(
            scope: TestScope,
            names: List<String>?,
            isByNumber: Boolean,
        ): List<EntryDetailsScreenState.Loaded> {
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            val database = DatabaseBindings.providesDatabase(driver)
            driver.seedManga(MANGA, chapterId = 101L)
            val chapters: ChapterRepository = ChapterRepositoryImpl(database)
            val _ = chapters.updateFromRemote(listOf(101L), emptyList(), emptyList())
            val mangas = MangaRepositoryImpl(database)
            val flags = if (isByNumber) Manga.CHAPTER_DISPLAY_NUMBER else Manga.CHAPTER_DISPLAY_NAME
            val _ = mangas.update(MangaUpdate(MANGA) { chapterFlags = flags })
            val release = CompletableDeferred<Unit>()
            val update = mockk<UpdateMangaFromRemote> {
                coEvery { this@mockk.invoke(any<Source>(), any(), any(), any(), any(), any(), any()) } coAnswers {
                    release.await()
                    if (names == null) return@coAnswers Result.failure(IOException("offline"))
                    val added = names.mapIndexed { i, name ->
                        Chapter.create().copy(mangaId = MANGA, url = "/$i", name = name, chapterNumber = numberOf(name))
                    }
                    val _ = chapters.updateFromRemote(emptyList(), added, emptyList())
                    Result.success(RemoteMangaUpdate(secondArg(), emptyList()))
                }
            }
            val store = ViewModelStore()
            val model = mangaDetailsModel(
                MANGA,
                mangas,
                chapters,
                longArrayOf(MANGA),
                updateMangaFromRemote = update,
                localSeriesRelink = mockk { coEvery { offerAfterFailure(any(), any(), any()) } returns null },
            ).also { store.put("manga", it) }
            return try {
                MangaEntryAdapter(model, mockk(relaxed = true), noDuplicateMarking(), noVolumePicking(), ALIASES)
                    .statesUntilLoaded { release.complete(Unit) }
            } finally {
                val job = model.viewModelScope.coroutineContext.job
                store.clear()
                job.join()
                driver.close()
            }
        }

        private companion object {
            const val MANGA = 1L
        }
    }

    class NovelProbe : Probe {
        override fun toString() = "novel"

        override suspend fun fetched(
            scope: TestScope,
            names: List<String>?,
            isByNumber: Boolean,
        ): List<EntryDetailsScreenState.Loaded> =
            NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
                val release = CompletableDeferred<Unit>()
                val source = harness.source("alpha")
                source.details = {
                    release.await()
                    if (names == null) throw IOException("offline")
                    SourceNovel(
                        path = "/novel",
                        chapters = names.mapIndexed { i, name ->
                            ChapterItem(name, "/$i", chapterNumber = numberOf(name))
                        },
                    )
                }
                val novel = harness.novel(source)
                val flags = if (isByNumber) NovelChapterFlags.DISPLAY_NUMBER else NovelChapterFlags.DISPLAY_NAME
                harness.updateNovel(novel) { chapterFlags = flags or NovelChapterFlags.DISPLAY_LOCAL }
                val model = harness.openDetails(novel)
                NovelEntryAdapter(model, mockk(relaxed = true), noDuplicateMarking(), noVolumePicking(), ALIASES)
                    .statesUntilLoaded { release.complete(Unit) }
            }
    }
}
