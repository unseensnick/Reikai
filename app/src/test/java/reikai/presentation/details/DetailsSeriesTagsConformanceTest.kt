package reikai.presentation.details

import android.media.MediaScannerConnection
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.domain.manga.model.downloadedFilter
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.getNameForMangaInfo
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.manga.mangaDetailsModel
import eu.kanade.tachiyomi.ui.manga.seedManga
import exh.debug.DebugToggles
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.library.LabelledTag
import reikai.domain.library.TagAlias
import reikai.domain.library.TagAliases
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.model.NovelCover
import reikai.presentation.reader.NovelReaderViewModelHarness
import reikai.translate.CountingEngine
import reikai.translate.DetailsTranslationApp
import reikai.util.resetVirtualDispatchers
import reikai.util.stubUniFileStatics
import reikai.util.unstubUniFileStatics
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.TriState
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.chapter.ChapterRepositoryImpl
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import java.io.File

/**
 * A merged series' details page under All shows the series' tags as the library reads them, for both types,
 * and its header's other titles are the raw titles of the sources the view stands for. A source chip's header
 * reads that source's own custom info.
 */
class DetailsSeriesTagsConformanceTest {

    /** A two-source series, the anchor and one sibling, as the details page of the anchor opens it. */
    @TempDir
    lateinit var root: File

    class Series(
        val anchorTags: List<String> = ANCHOR_TAGS,
        val siblingTags: List<String> = SIBLING_TAGS,
        val customTags: List<String>? = null,
        val customTitle: String? = null,
        val merged: Boolean = true,
        // The sibling's own Edit info cover, which its chip shows in the header
        val siblingCustomCover: String? = null,
        val aliases: MutableStateFlow<TagAliases> = MutableStateFlow(TagAliases.NONE),
        val translations: DetailsPageTranslations? = null,
    )

    class Opened(
        val behavior: EntryDetailsBehavior,
        val anchor: Long,
        val sibling: Long,
        val selectSibling: () -> Unit,
        val retagSibling: suspend (List<String>) -> Unit,
    )

    interface Probe {
        suspend fun <T> opened(scope: TestScope, series: Series, block: suspend (Opened) -> T): T
    }

    @BeforeEach
    fun setUp() {
        virtualDispatchers(UnconfinedTestDispatcher())
        mockkStatic(DOWNLOADED_FILTER_FILE)
        every { any<Manga>().downloadedFilter(any()) } returns TriState.DISABLED
        mockkObject(DebugToggles.ENABLE_EXH_ROOT_REDIRECT)
        every { DebugToggles.ENABLE_EXH_ROOT_REDIRECT.enabled } returns DebugToggles.ENABLE_EXH_ROOT_REDIRECT.default
        mockkStatic(SOURCE_EXTENSIONS_FILE)
        every { any<Source>().getNameForMangaInfo(any()) } returns "source"
    }

    @AfterEach
    fun tearDown() {
        unstubUniFileStatics()
        unmockkAll()
        resetVirtualDispatchers()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `All shows every source's tags, the anchor's first and each tag once`(probe: Probe) = runTest {
        probe.opened(this, Series()) { it.settled(it.anchor).labels } shouldBe
            listOf("Action", "Drama", "Comedy")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a source chip shows that source's own tags, labelled and each once`(probe: Probe) = runTest {
        probe.opened(this, Series()) { it.settled(it.sibling, it.selectSibling).labels } shouldBe
            listOf("Drama", "Comedy")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a new alias shows on the open page under its target, keeping the source's spelling`(probe: Probe) = runTest {
        val series = Series()
        probe.opened(this, series) { opened ->
            val _ = opened.settled(opened.anchor)
            series.aliases.value = TagAliases(listOf(TagAlias("comedy", "Humour")))
            opened.settled(opened.anchor) { "Humour" in it.labels.orEmpty() }.details.tags
        } shouldBe
            listOf(LabelledTag("Action", "Action"), LabelledTag("Drama", "Drama"), LabelledTag("Humour", "Comedy"))
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `Edit info tags replace every source's own under All`(probe: Probe) = runTest {
        probe.opened(this, Series(customTags = listOf("Mine"))) { it.settled(it.anchor).labels } shouldBe
            listOf("Mine")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a sibling's new tags reach All with no chapter change`(probe: Probe) = runTest {
        probe.opened(this, Series()) { opened ->
            val _ = opened.settled(opened.anchor)
            opened.retagSibling(listOf("Horror"))
            opened.settled(opened.anchor) { "Horror" in it.labels.orEmpty() }.labels
        } shouldBe listOf("Action", "Drama", "Horror")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a source chip under an Edit info title lists that source's own title`(probe: Probe) = runTest {
        probe.opened(this, Series(customTitle = "Mine")) {
            it.settled(it.sibling, it.selectSibling).details.header.altTitles
        } shouldBe listOf(SIBLING_TITLE)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `All under an Edit info title lists every source's own title`(probe: Probe) = runTest {
        probe.opened(this, Series(customTitle = "Mine")) {
            it.settled(it.anchor) { state ->
                SIBLING_TITLE in state.details.header.altTitles
            }.details.header.altTitles.size
        } shouldBe 2
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `an unmerged entry under an Edit info title lists its own source's title`(probe: Probe) = runTest {
        probe.opened(this, Series(customTitle = "Mine", merged = false)) { opened ->
            withTimeout(30_000) {
                opened.behavior.state.filterIsInstance<EntryDetailsScreenState.Loaded>()
                    .first { it.details.header.title == "Mine" }
            }.details.header.altTitles
        } shouldBe listOf(ANCHOR_TITLE)
    }

    /** The chip's own custom info reaches the header: the cover viewer opens the same row (HeaderCoverViewerConformanceTest). */
    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a source chip shows that source's Edit info cover in the header`(probe: Probe) = runTest {
        probe.opened(this, Series(siblingCustomCover = "sibling-custom")) {
            when (val cover = it.settled(it.sibling, it.selectSibling).details.header.coverModel) {
                is Manga -> cover.thumbnailUrl
                is NovelCover -> cover.url
                else -> error("no cover")
            }
        } shouldBe "sibling-custom"
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a page offers its source's own texts to translate`(probe: Probe) = runTest {
        val texts = probe.opened(this, Series()) { it.settled(it.sibling, it.selectSibling).pageTexts!! }

        texts.title shouldBe SIBLING_TITLE
        texts.tags shouldBe listOf("Drama", "Comedy")
    }

    // The user's own words are theirs to keep, and an alias is a label they chose
    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a title and tags from Edit info are not offered to translate`(probe: Probe) = runTest {
        val series = Series(customTitle = "Mine", customTags = listOf("My tag"))

        val texts = probe.opened(this, series) {
            it.settled(it.anchor) { state -> state.details.header.title == "Mine" }.pageTexts!!
        }

        texts.title shouldBe null
        texts.tags shouldBe emptyList()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a tag an alias names is not offered to translate`(probe: Probe) = runTest {
        val series = Series(aliases = MutableStateFlow(TagAliases(listOf(TagAlias("comedy", "Humour")))))

        probe.opened(this, series) { it.settled(it.anchor).pageTexts!!.tags } shouldBe listOf("Action", "Drama")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `Translate shows the title and tags translated, the originals staying what the page is known by`(probe: Probe) =
        runTest {
            mockkStatic(MediaScannerConnection::class)
            every { MediaScannerConnection.scanFile(any(), any(), any(), any()) } just Runs
            stubUniFileStatics()
            val app = DetailsTranslationApp(this, root, CountingEngine("Free", charges = false))

            val shown = probe.opened(this, Series(translations = app.pages)) { opened ->
                val _ = opened.settled(opened.anchor) { it.translation.line != null }
                opened.behavior.translation!!.translate()
                opened.settled(opened.anchor) { it.translation.line is DetailsTranslationLine.Translated }.details
            }

            (shown.header.shownTitle to shown.header.title) shouldBe ("Free $ANCHOR_TITLE" to ANCHOR_TITLE)
            shown.tags?.first() shouldBe LabelledTag("Action", "Action", "Free Action")
        }

    @Test
    fun `a gallery anchor keeps its grouped chips and shows the other sources' tags in a row of their own`() =
        runTest {
            val series = Series(anchorTags = listOf("female: x", "male: y"), siblingTags = listOf("Comedy"))

            MangaProbe().opened(this, series) { opened ->
                val gallery = opened.settled(opened.anchor).capabilities.mangaGallery!!
                gallery.rawGenre to gallery.chips()?.tags?.mapValues { (_, tags) -> tags.map { it.text } }
            } shouldBe (
                listOf("female: x", "male: y") to
                    mapOf("female" to listOf("x"), "male" to listOf("y"), "" to listOf("Comedy"))
                )
        }

    @Test
    fun `a gallery's tags show as its source sent them, aliases aside`() = runTest {
        val gallery = listOf("female: x", "male: y")
        val series = Series(
            anchorTags = gallery,
            siblingTags = listOf("Comedy"),
            aliases = MutableStateFlow(TagAliases(listOf(TagAlias("female: x", "Other")))),
        )

        MangaProbe().opened(this, series) { it.settled(it.anchor).details.tags } shouldBe
            (gallery + "Comedy").map { LabelledTag(it, it) }
    }

    companion object {
        private const val DOWNLOADED_FILTER_FILE = "eu.kanade.domain.manga.model.MangaKt"
        private const val SOURCE_EXTENSIONS_FILE = "eu.kanade.tachiyomi.source.SourceExtensionsKt"
        val ANCHOR_TAGS = listOf("Action", "Drama")
        val SIBLING_TAGS = listOf("drama", "Comedy", "COMEDY")
        const val ANCHOR_TITLE = "Anchor title"
        const val SIBLING_TITLE = "Sibling title"

        @JvmStatic
        fun probes() = listOf(MangaProbe(), NovelProbe())

        val EntryDetailsScreenState.Loaded.labels get() = details.tags?.map { it.label }

        /** The loaded state viewing [viewed] with both sources' chips, once [ready] holds; [select] picks a chip first. */
        suspend fun Opened.settled(
            viewed: Long,
            select: (() -> Unit)? = null,
            ready: (EntryDetailsScreenState.Loaded) -> Boolean = { true },
        ): EntryDetailsScreenState.Loaded = withTimeout(30_000) {
            val loaded = behavior.state.filterIsInstance<EntryDetailsScreenState.Loaded>()
            loaded.first { it.mergeSources.size == 2 }
            select?.invoke()
            loaded.first { it.mergeSources.size == 2 && it.viewedEntryId == viewed && ready(it) }
        }
    }

    class MangaProbe : Probe {
        override fun toString() = "manga"

        override suspend fun <T> opened(scope: TestScope, series: Series, block: suspend (Opened) -> T): T {
            val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
            Database.Schema.create(driver).await()
            val database = DatabaseBindings.providesDatabase(driver)
            val mangas = MangaRepositoryImpl(database)
            driver.seedManga(ANCHOR, chapterId = 10L, sourceId = ANCHOR_SOURCE)
            driver.seedManga(SIBLING, chapterId = 20L, sourceId = SIBLING_SOURCE)
            mangas.retag(ANCHOR, series.anchorTags, ANCHOR_TITLE)
            mangas.retag(SIBLING, series.siblingTags, SIBLING_TITLE)
            val sources = mockk<SourceManager>(relaxed = true) {
                coEvery { getOrStub(any()) } answers { httpSource(firstArg<Long>()) }
            }
            val store = ViewModelStore()
            val model = mangaDetailsModel(
                ANCHOR,
                mangas,
                ChapterRepositoryImpl(database),
                if (series.merged) longArrayOf(ANCHOR, SIBLING) else longArrayOf(ANCHOR),
                sourceManager = sources,
                customInfo = buildMap {
                    if (series.customTags != null || series.customTitle != null) {
                        put(ANCHOR, CustomMangaInfo(ANCHOR, title = series.customTitle, genre = series.customTags))
                    }
                    series.siblingCustomCover?.let { put(SIBLING, CustomMangaInfo(SIBLING, thumbnailUrl = it)) }
                },
            ).also { store.put("manga", it) }
            return try {
                block(
                    Opened(
                        MangaEntryAdapter(
                            model,
                            mockk(relaxed = true),
                            noDuplicateMarking(),
                            noVolumePicking(),
                            series.aliases,
                            translations = series.translations,
                        ),
                        ANCHOR,
                        SIBLING,
                        selectSibling = { model.selectSource(SIBLING) },
                        retagSibling = { mangas.retag(SIBLING, it) },
                    ),
                )
            } finally {
                val job = model.viewModelScope.coroutineContext.job
                store.clear()
                job.join()
                driver.close()
            }
        }

        /** Stores [tags] (and a [title]) as [id]'s source values, as a details refresh writes them. */
        private suspend fun MangaRepository.retag(id: Long, tags: List<String>, title: String? = null) {
            val manga = getMangaById(id)
            val _ = updateRemote(
                MangaRemoteUpdate(
                    id = id,
                    title = title ?: manga.title,
                    author = manga.author,
                    artist = manga.artist,
                    description = manga.description,
                    genre = tags,
                    status = manga.status,
                    thumbnailUrl = manga.thumbnailUrl,
                    updateStrategy = manga.updateStrategy,
                    memo = manga.memo,
                    initialized = manga.initialized,
                    coverLastModified = manga.coverLastModified,
                ),
            )
        }

        private fun httpSource(sourceId: Long): HttpSource = mockk<HttpSource>(relaxed = true) {
            every { id } returns sourceId
            every { name } returns "src$sourceId"
        }

        private companion object {
            const val ANCHOR = 1L
            const val SIBLING = 2L
            const val ANCHOR_SOURCE = 7L
            const val SIBLING_SOURCE = 8L
        }
    }

    class NovelProbe : Probe {
        override fun toString() = "novel"

        override suspend fun <T> opened(scope: TestScope, series: Series, block: suspend (Opened) -> T): T =
            NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
                val anchor = harness.novel(harness.source("alpha"), title = ANCHOR_TITLE)
                val sibling = harness.novel(harness.source("beta"), title = SIBLING_TITLE)
                harness.updateNovel(anchor) { genre = series.anchorTags }
                harness.updateNovel(sibling) { genre = series.siblingTags }
                if (series.customTags != null || series.customTitle != null) {
                    harness.customInfo[anchor] =
                        CustomNovelInfo(anchor, title = series.customTitle, genre = series.customTags)
                }
                series.siblingCustomCover?.let {
                    harness.customInfo[sibling] =
                        CustomNovelInfo(sibling, thumbnailUrl = it)
                }
                if (series.merged) harness.merge(anchor, sibling)
                val model = harness.openDetails(anchor)
                block(
                    Opened(
                        NovelEntryAdapter(
                            model,
                            mockk(relaxed = true),
                            noDuplicateMarking(),
                            noVolumePicking(),
                            series.aliases,
                            translations = series.translations,
                        ),
                        anchor,
                        sibling,
                        selectSibling = { model.selectSource(sibling) },
                        retagSibling = { tags -> harness.updateNovel(sibling) { genre = tags } },
                    ),
                )
            }
    }
}
