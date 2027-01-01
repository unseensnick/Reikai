package reikai.presentation.reader

import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.manga.MergedChapterProvider
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.renderStoredStitch
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.domain.library.service.LibraryPreferences

/**
 * The reader's trim behind it ("after reading automatically delete", no slots kept) also deletes the
 * copies "mark duplicate read" marked read along with the chapter it retires (mihonapp/mihon#3030), by
 * the shared [reikai.domain.reader.duplicatesOfRead] rule. Pinned once over both readers.
 *
 * One entry lists chapters 1, 2 and 3 by group "x" and a copy of 2 by group "y"; the reader opens on 1
 * and two Nexts finish 1 and 2. Each type answers with the chapters queued for deletion, by label.
 */
class DeleteDuplicatesBehindReaderConformanceTest {

    interface Probe {
        suspend fun queuedForDeletion(scope: TestScope, markDuplicates: Boolean): Set<String>

        /** A series merged from a public source and one in incognito, each with chapter 1 and 2, stitched
         *  by number: what is queued once a Next finishes the public chapter 1. */
        suspend fun queuedWithPrivateCopy(scope: TestScope): Set<String>

        /** The same series with chapter 1 on the second source alone and read, one slot kept: what is queued once
         *  a Next finishes the public chapter 2, with that source in [incognito] or not. */
        suspend fun queuedBehindPublic(scope: TestScope, incognito: Boolean): Set<String>
    }

    @BeforeEach
    fun setUp() {
        virtualDispatchers()
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a copy marked read with a retired chapter is deleted with it`(probe: Probe) = runTest {
        probe.queuedForDeletion(this, markDuplicates = true) shouldBe setOf("1", "2", "2y")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `without mark duplicate read only the retired chapters are deleted`(probe: Probe) = runTest {
        probe.queuedForDeletion(this, markDuplicates = false) shouldBe setOf("1", "2")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a copy on a source in incognito stays on disk`(probe: Probe) = runTest {
        probe.queuedWithPrivateCopy(this) shouldBe setOf("public 1")
    }

    /** Finished from a public chapter, the one a slot behind is still the private source's own. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a retired chapter on a source in incognito stays on disk`(probe: Probe) = runTest {
        probe.queuedBehindPublic(this, incognito = true) shouldBe emptySet()
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("probes")
    fun `a retired chapter on another source of the series is deleted`(probe: Probe) = runTest {
        probe.queuedBehindPublic(this, incognito = false) shouldBe setOf("1")
    }

    companion object {
        @JvmStatic
        fun probes() = listOf(MangaProbe(), NovelProbe())

        private fun markDuplicateSetting(on: Boolean) = buildSet {
            add(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_NEW)
            if (on) add(LibraryPreferences.MARK_DUPLICATE_CHAPTER_READ_EXISTING)
        }
    }

    class MangaProbe : Probe {
        override fun toString() = "manga"

        override suspend fun queuedForDeletion(scope: TestScope, markDuplicates: Boolean): Set<String> =
            MangaReaderViewModelHarness.create().use { harness ->
                val manga = harness.manga(1L, source = 100L, title = "Series")
                harness.chapter(10L, manga, 1.0, scanlator = "x", name = "Chapter 1")
                harness.chapter(20L, manga, 2.0, scanlator = "x", name = "Chapter 2")
                harness.chapter(21L, manga, 2.0, scanlator = "y", name = "Ch. 2")
                harness.chapter(30L, manga, 3.0, scanlator = "x", name = "Chapter 3")
                val labels = mapOf(10L to "1", 20L to "2", 21L to "2y", 30L to "3")
                val queued = mutableSetOf<String>()
                val prefs = mapOf(
                    "mark_read_on_skip" to true,
                    "skip_dupe" to true,
                    "remove_after_read_slots" to 0,
                    "mark_duplicate_read_chapter_read" to markDuplicateSetting(markDuplicates),
                )
                harness.open(
                    manga,
                    chapterId = 10L,
                    preferences = prefs,
                    onEnqueueDelete = { chapters -> chapters.forEach { queued += labels.getValue(it.id) } },
                ) { model, _ ->
                    harness.nextAndSettle(model)
                    harness.nextAndSettle(model)
                }
                queued
            }

        override suspend fun queuedWithPrivateCopy(scope: TestScope): Set<String> =
            MangaReaderViewModelHarness.create().use { harness ->
                val public = harness.manga(1L, source = 100L, title = "Public")
                val private = harness.manga(2L, source = 200L, title = "Private")
                // Newest first, as a manga source lists them; unit by unit, the public copy leading.
                val publicChapters = listOf(harness.chapter(20L, public, 2.0), harness.chapter(10L, public, 1.0))
                val privateChapters = listOf(harness.chapter(21L, private, 2.0), harness.chapter(11L, private, 1.0))
                val stitch = publicChapters.indices.flatMap { unit ->
                    listOf(
                        ChapterUnit(chapterId = publicChapters[unit].id, unit = unit, copyOrder = 0),
                        ChapterUnit(chapterId = privateChapters[unit].id, unit = unit, copyOrder = 1),
                    )
                }
                val pooled = publicChapters + privateChapters
                val group = MergedChapterProvider.Group(
                    mangaById = mapOf(public.id to public, private.id to private),
                    chapters = renderStoredStitch(pooled, stitch) { it.id }
                        .mapIndexed { index, chapter -> chapter.copy(sourceOrder = index.toLong()) },
                    sourceNameByMangaId = mapOf(public.id to "Public", private.id to "Private"),
                    stitch = stitch,
                    pooledChapters = pooled,
                )
                val labels = mapOf(10L to "public 1", 11L to "private 1", 20L to "public 2", 21L to "private 2")
                val queued = mutableSetOf<String>()
                harness.open(
                    public,
                    chapterId = 10L,
                    group = group,
                    preferences = mapOf(
                        "mark_read_on_skip" to true,
                        "remove_after_read_slots" to 0,
                        "mark_duplicate_read_chapter_read" to markDuplicateSetting(true),
                    ),
                    incognito = setOf(private.source),
                    onEnqueueDelete = { chapters -> chapters.forEach { queued += labels.getValue(it.id) } },
                ) { model, _ ->
                    harness.nextAndSettle(model)
                }
                queued
            }

        override suspend fun queuedBehindPublic(scope: TestScope, incognito: Boolean): Set<String> =
            MangaReaderViewModelHarness.create().use { harness ->
                val public = harness.manga(1L, source = 100L, title = "Public")
                val private = harness.manga(2L, source = 200L, title = "Private")
                val pooled = listOf(
                    harness.chapter(30L, public, 3.0),
                    harness.chapter(20L, public, 2.0),
                    harness.chapter(11L, private, 1.0),
                )
                harness.setRead(11L, read = true)
                val stitch = pooled.mapIndexed { unit, chapter -> ChapterUnit(chapter.id, unit, copyOrder = 0) }
                val group = MergedChapterProvider.Group(
                    mangaById = mapOf(public.id to public, private.id to private),
                    chapters = pooled.mapIndexed { index, chapter ->
                        chapter.copy(sourceOrder = index.toLong(), read = chapter.id == 11L)
                    },
                    sourceNameByMangaId = mapOf(public.id to "Public", private.id to "Private"),
                    stitch = stitch,
                    pooledChapters = pooled,
                )
                val labels = mapOf(11L to "1", 20L to "2", 30L to "3")
                val queued = mutableSetOf<String>()
                harness.open(
                    public,
                    chapterId = 20L,
                    group = group,
                    preferences = mapOf("mark_read_on_skip" to true, "remove_after_read_slots" to 1),
                    incognito = setOfNotNull(private.source.takeIf { incognito }),
                    onEnqueueDelete = { chapters -> chapters.forEach { queued += labels.getValue(it.id) } },
                ) { model, _ ->
                    harness.nextAndSettle(model)
                }
                queued
            }

        private suspend fun MangaReaderViewModelHarness.nextAndSettle(model: ReaderViewModel) =
            settle(model) { val _ = model.loadNextChapter() }
    }

    class NovelProbe : Probe {
        override fun toString() = "novel"

        override suspend fun queuedForDeletion(scope: TestScope, markDuplicates: Boolean): Set<String> =
            NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
                harness.novelPreferences.readerMarkReadOnSkip().set(true)
                harness.novelPreferences.readerSkipDuplicateChapters().set(true)
                harness.novelPreferences.removeAfterReadSlots().set(0)
                harness.libraryPreferences.markDuplicateReadChapterAsRead.set(markDuplicateSetting(markDuplicates))
                val novel = harness.novel(harness.source("src"))
                val one = harness.chapter(novel, 1.0, scanlator = "x")
                val two = harness.chapter(novel, 2.0, scanlator = "x")
                val copy = harness.chapter(novel, 2.0, url = "/2-y", sourceOrder = 3L, scanlator = "y")
                val three = harness.chapter(novel, 3.0, sourceOrder = 4L, scanlator = "x")
                val labels = mapOf(one.id to "1", two.id to "2", copy.id to "2y", three.id to "3")
                val model = harness.open(novel, one.id)
                scope.advanceUntilIdle()

                val _ = model.nextChapter()
                scope.advanceUntilIdle()
                val _ = model.nextChapter()
                scope.advanceUntilIdle()

                harness.pendingDeletes.mapTo(mutableSetOf()) { labels.getValue(it.id) }
            }

        override suspend fun queuedWithPrivateCopy(scope: TestScope): Set<String> =
            NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
                harness.novelPreferences.readerMarkReadOnSkip().set(true)
                harness.novelPreferences.removeAfterReadSlots().set(0)
                harness.libraryPreferences.markDuplicateReadChapterAsRead.set(markDuplicateSetting(true))
                val publicSource = harness.source("alpha")
                val privateSource = harness.source("beta")
                val public = harness.novel(publicSource)
                val private = harness.novel(privateSource)
                val opened = harness.chapter(public, 1.0)
                val second = harness.chapter(public, 2.0)
                val privateCopy = harness.chapter(private, 1.0)
                val privateSecond = harness.chapter(private, 2.0)
                harness.merge(public, private)
                harness.incognito(privateSource)
                val labels = mapOf(
                    opened.id to "public 1",
                    second.id to "public 2",
                    privateCopy.id to "private 1",
                    privateSecond.id to "private 2",
                )
                val model = harness.open(public, opened.id)
                scope.advanceUntilIdle()

                val _ = model.nextChapter()
                scope.advanceUntilIdle()

                harness.pendingDeletes.mapTo(mutableSetOf()) { labels.getValue(it.id) }
            }

        override suspend fun queuedBehindPublic(scope: TestScope, incognito: Boolean): Set<String> =
            NovelReaderViewModelHarness.create(scope.testScheduler).use { harness ->
                harness.novelPreferences.readerMarkReadOnSkip().set(true)
                harness.novelPreferences.removeAfterReadSlots().set(1)
                val privateSource = harness.source("beta")
                val public = harness.novel(harness.source("alpha"))
                val private = harness.novel(privateSource)
                val first = harness.chapter(private, 1.0)
                // A chapter both hold, which is what places the one before it
                harness.chapter(private, 2.0)
                val opened = harness.chapter(public, 2.0)
                harness.chapter(public, 3.0)
                harness.merge(public, private)
                if (incognito) harness.incognito(privateSource)
                harness.markRead(first, read = true)
                val model = harness.open(public, opened.id)
                scope.advanceUntilIdle()

                val _ = model.nextChapter()
                scope.advanceUntilIdle()

                harness.pendingDeletes.mapTo(mutableSetOf()) { if (it.id == first.id) "1" else "other" }
            }
    }
}
