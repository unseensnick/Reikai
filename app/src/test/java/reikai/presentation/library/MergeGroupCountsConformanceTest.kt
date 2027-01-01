package reikai.presentation.library

import eu.kanade.tachiyomi.ui.library.LibraryItem
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import mihon.domain.library.model.search.QueryNode
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.domain.merge.MergedGroupCounts
import reikai.domain.novel.model.LibraryNovel
import reikai.domain.novel.model.Novel
import reikai.novel.local.LocalNovelSource
import reikai.presentation.library.novels.NovelMergeCollapse
import reikai.presentation.library.novels.toLibraryRow
import tachiyomi.core.common.preference.TriState
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.model.Source
import tachiyomi.source.local.LocalSource
import kotlin.time.Instant

/**
 * A merged group's counts, pinned once over both library collapses. Group 7 holds entries 1 (leading,
 * the most chapters, nothing read or bookmarked) and 2; group 8 holds 3 and 4 and is always stitched,
 * so the stitched maps are never empty and an absent group 7 means it has not been stitched yet.
 */
class MergeGroupCountsConformanceTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a group not stitched yet keeps its leading source's own unread count`(collapse: GroupCountCollapse) =
        runTest {
            collapse.group7(stitched = null, stitchedDownloads = null).unreadCount shouldBe 10L
        }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a stitched group reports its deduplicated unread count`(collapse: GroupCountCollapse) = runTest {
        collapse.group7(stitched = counts(total = 6), stitchedDownloads = null).unreadCount shouldBe 6L
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a group not stitched yet sums its members' downloads`(collapse: GroupCountCollapse) = runTest {
        collapse.group7(stitched = null, stitchedDownloads = null).downloadCount shouldBe 5
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a stitched group counts each chapter it holds on disk once`(collapse: GroupCountCollapse) = runTest {
        collapse.group7(stitched = null, stitchedDownloads = 2).downloadCount shouldBe 2
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a group read only on a sibling source is started`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = readAndBookmarkedOnSibling, stitchedDownloads = null)

        libraryFilterMatches(row, filterPrefs(started = TriState.ENABLED_NOT), filterFields) shouldBe false
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a group bookmarked only on a sibling source is bookmarked`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = readAndBookmarkedOnSibling, stitchedDownloads = null)

        libraryFilterMatches(row, filterPrefs(bookmarked = TriState.ENABLED_IS), filterFields) shouldBe true
    }

    /** Right after an app update, which empties the stitches, or a large library's filters would miss them. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a group not stitched yet is started and bookmarked by any source`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = null, stitchedDownloads = null)

        libraryFilterMatches(row, filterPrefs(started = TriState.ENABLED_IS), filterFields) shouldBe true
        libraryFilterMatches(row, filterPrefs(bookmarked = TriState.ENABLED_IS), filterFields) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a stitched group searches on its read count`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = readAndBookmarkedOnSibling, stitchedDownloads = null)

        queryFields.readCount(row) shouldBe 1L
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a stitched group searches on its chapter count`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = readAndBookmarkedOnSibling, stitchedDownloads = null)

        queryFields.totalChapters(row) shouldBe 11L
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a stitched group sorts on its chapter count`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = readAndBookmarkedOnSibling, stitchedDownloads = null)

        sortFields.totalChapters(row) shouldBe 11L
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a merged row reports the most recent read across its group`(collapse: GroupCountCollapse) = runTest {
        collapse.group7(stitched = null, stitchedDownloads = null).libraryManga.lastRead shouldBe
            Instant.fromEpochMilliseconds(500L)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a group whose sibling is local passes the Downloaded filter`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = null, stitchedDownloads = 0, localSibling = true)

        libraryFilterMatches(row, filterPrefs(downloaded = TriState.ENABLED_IS), filterFields) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a group whose sibling is local passes the Local filter`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = null, stitchedDownloads = 0, localSibling = true)

        libraryFilterMatches(row, filterPrefs(local = TriState.ENABLED_IS), filterFields) shouldBe true
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a group whose sibling is local is dropped when Local is excluded`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = null, stitchedDownloads = 0, localSibling = true)

        libraryFilterMatches(row, filterPrefs(local = TriState.ENABLED_NOT), filterFields) shouldBe false
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("collapses")
    fun `a group with no local source is dropped by the Local filter`(collapse: GroupCountCollapse) = runTest {
        val row = collapse.group7(stitched = null, stitchedDownloads = 0)

        libraryFilterMatches(row, filterPrefs(local = TriState.ENABLED_IS), filterFields) shouldBe false
    }

    @ParameterizedTest(name = "{0}, local sibling {1}")
    @MethodSource("collapsesWithLocalSibling")
    fun `the Local filter keeps exactly what a source local search finds`(
        collapse: GroupCountCollapse,
        localSibling: Boolean,
    ) = runTest {
        val row = collapse.group7(stitched = null, stitchedDownloads = 0, localSibling = localSibling)

        libraryFilterMatches(row, filterPrefs(local = TriState.ENABLED_IS), filterFields) shouldBe
            libraryQueryMatches(QueryNode.from("source:local"), row, queryFields)
    }

    companion object {
        @JvmStatic
        fun collapses() = listOf(MangaGroupCountCollapse(), NovelGroupCountCollapse())

        @JvmStatic
        fun collapsesWithLocalSibling() = collapses().flatMap { collapse ->
            listOf(true, false).map { Arguments.of(collapse, it) }
        }
    }
}

/**
 * One type's collapse over the fixture the test describes, returning group 7's library row; [localSibling]
 * makes entry 2 a local series.
 */
interface GroupCountCollapse {
    suspend fun group7(
        stitched: MergedGroupCounts?,
        stitchedDownloads: Int?,
        localSibling: Boolean = false,
    ): LibraryItem
}

private fun counts(total: Long, read: Long = 0, bookmarked: Long = 0) = MergedGroupCounts(total, read, bookmarked)

/** The lead has nothing read or bookmarked; its sibling carries one read and one bookmarked chapter. */
private val readAndBookmarkedOnSibling = counts(total = 11, read = 1, bookmarked = 1)

private val filterFields = libraryItemFilterFields(
    sourceKey = { "" },
    adultSource = { false },
    lewdSourceName = { null },
    trackerIds = { emptyList() },
)
private val queryFields = libraryItemQueryFields(sourceKey = { "" })
private val sortFields = libraryItemSortFields(trackerMean = { 0.0 })

private fun filterPrefs(
    started: TriState = TriState.DISABLED,
    bookmarked: TriState = TriState.DISABLED,
    downloaded: TriState = TriState.DISABLED,
    local: TriState = TriState.DISABLED,
) =
    LibraryFilterPrefs(
        downloaded = downloaded,
        local = local,
        unread = TriState.DISABLED,
        started = started,
        bookmarked = bookmarked,
        completed = TriState.DISABLED,
        intervalCustom = TriState.DISABLED,
        lewd = TriState.DISABLED,
        includedTracks = emptySet(),
        excludedTracks = emptySet(),
        categoriesActive = false,
        categoriesInclude = emptySet(),
        categoriesExclude = emptySet(),
    )

/** Entry id to (chapters, unread, downloads). */
private val members = mapOf(
    1L to Triple(10L, 10L, 2),
    2L to Triple(4L, 3L, 3),
    3L to Triple(1L, 0L, 0),
    4L to Triple(1L, 0L, 0),
)
private val membership = mapOf(1L to 7L, 2L to 7L, 3L to 8L, 4L to 8L)

/** The leading entry 1 was read before its sibling 2. */
private val lastReads = mapOf(1L to 100L, 2L to 500L)

private fun <T : Any> stitched(group7: T?, group8: T): Map<Long, T> = buildMap {
    put(8L, group8)
    group7?.let { put(7L, it) }
}

class MangaGroupCountCollapse : GroupCountCollapse {

    override fun toString() = "manga"

    override suspend fun group7(
        stitched: MergedGroupCounts?,
        stitchedDownloads: Int?,
        localSibling: Boolean,
    ): LibraryItem {
        val items = members.map { (id, counts) ->
            val (chapters, unread, downloads) = counts
            val local = localSibling && id == 2L
            LibraryItem(
                libraryManga = LibraryManga(
                    manga = Manga.create().copy(id = id, source = if (local) LocalSource.ID else 100L),
                    categories = emptyList(),
                    totalChapters = chapters,
                    readCount = chapters - unread,
                    bookmarkCount = if (id == 2L) 1 else 0,
                    latestUpload = null,
                    chapterFetchedAt = null,
                    lastRead = lastReads[id]?.let(Instant::fromEpochMilliseconds),
                ),
                downloadCount = downloads,
                unreadCount = unread,
                isLocal = local,
                badges = LibraryItem.Badges(
                    downloadCount = downloads,
                    unreadCount = unread,
                    isLocal = local,
                    sourceLanguage = "",
                ),
            )
        }
        return MangaMergeCollapse.collapse(
            items,
            membership,
            mergingEnabled = true,
            showMergeSourceIcons = false,
            resolveSource = { Source(id = it, lang = "en", name = "", supportsLatest = false, isStub = false) },
            mergedCountsByGroup = stitched(stitched, counts(total = 1, read = 1)),
            mergedDownloadsByGroup = stitched(stitchedDownloads, 0),
            badgePrefs = LibraryBadgePrefs(false, false, false, false, false),
        ).single { 1L in it.relatedMangaIds }
    }
}

class NovelGroupCountCollapse : GroupCountCollapse {

    override fun toString() = "novel"

    override suspend fun group7(
        stitched: MergedGroupCounts?,
        stitchedDownloads: Int?,
        localSibling: Boolean,
    ): LibraryItem {
        val library = members.map { (id, counts) ->
            val (chapters, unread, downloads) = counts
            val source = if (localSibling && id == 2L) LocalNovelSource.ID else "src"
            LibraryNovel(
                novel = Novel.create().copy(id = id, source = source, favoriteAt = Instant.fromEpochMilliseconds(0L)),
                categories = emptyList(),
                totalChapters = chapters,
                readCount = chapters - unread,
                bookmarkCount = if (id == 2L) 1 else 0,
                downloadCount = downloads.toLong(),
                latestUpload = null,
                chapterFetchedAt = null,
                lastRead = lastReads[id]?.let(Instant::fromEpochMilliseconds),
            )
        }
        return NovelMergeCollapse.collapse(
            library,
            membership,
            mergingEnabled = true,
            mergedCountsByGroup = stitched(stitched, counts(total = 1, read = 1)),
            mergedDownloadsByGroup = stitched(stitchedDownloads, 0),
        ).single { 1L in it.memberIds }.toLibraryRow(
            badgePrefs = LibraryBadgePrefs(false, false, false, false, false),
            showSourceIcons = false,
            querySource = { LibraryQuerySource(it, name = "", language = "", isLocal = LocalNovelSource.isLocal(it)) },
            localLanguages = emptyMap(),
            sourceBadge = { SourceBadge.Generic },
        )
    }
}
