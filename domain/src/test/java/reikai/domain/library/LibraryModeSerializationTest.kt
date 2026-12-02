package reikai.domain.library

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.domain.library.model.LibraryDisplayMode
import tachiyomi.domain.library.model.LibrarySort

/**
 * Every sort and display mode, Reikai's own included, is stored as the string an installed version already
 * saved, and reads back from it as itself. The strings are written out here rather than taken from the writer,
 * so renaming one on both sides fails instead of resetting every user who chose it to the default.
 */
class LibraryModeSerializationTest {

    @ParameterizedTest
    @MethodSource("sorts")
    fun `a sort is stored as its saved string and reads back from it`(sort: LibrarySort) {
        val saved = "${SORT_TYPES.getValue(sort.type)},${if (sort.isAscending) "ASCENDING" else "DESCENDING"}"

        sort.serialize() shouldBe saved
        LibrarySort.deserialize(saved) shouldBe sort
    }

    @ParameterizedTest
    @MethodSource("displayModes")
    fun `a display mode is stored as its saved string and reads back from it`(mode: LibraryDisplayMode) {
        val saved = DISPLAY_MODES.getValue(mode)

        mode.serialize() shouldBe saved
        LibraryDisplayMode.deserialize(saved) shouldBe mode
    }

    companion object {
        // A type or mode missing here fails its case, so a new one is pinned when it is added.
        private val SORT_TYPES = mapOf(
            LibrarySort.Type.Alphabetical to "ALPHABETICAL",
            LibrarySort.Type.LastRead to "LAST_READ",
            LibrarySort.Type.LastUpdate to "LAST_MANGA_UPDATE",
            LibrarySort.Type.UnreadCount to "UNREAD_COUNT",
            LibrarySort.Type.TotalChapters to "TOTAL_CHAPTERS",
            LibrarySort.Type.LatestChapter to "LATEST_CHAPTER",
            LibrarySort.Type.ChapterFetchDate to "CHAPTER_FETCH_DATE",
            LibrarySort.Type.DateAdded to "DATE_ADDED",
            LibrarySort.Type.TrackerMean to "TRACKER_MEAN",
            LibrarySort.Type.Downloaded to "DOWNLOADED",
            LibrarySort.Type.Manual to "MANUAL",
            LibrarySort.Type.Random to "RANDOM",
        )

        private val DISPLAY_MODES = mapOf(
            LibraryDisplayMode.CompactGrid to "COMPACT_GRID",
            LibraryDisplayMode.ComfortableGrid to "COMFORTABLE_GRID",
            LibraryDisplayMode.List to "LIST",
            LibraryDisplayMode.CoverOnlyGrid to "COVER_ONLY_GRID",
            LibraryDisplayMode.ComfortableGridPanorama to "COMFORTABLE_GRID_PANORAMA",
        )

        @JvmStatic
        fun sorts() = LibrarySort.types.flatMap { type -> LibrarySort.directions.map { LibrarySort(type, it) } }

        @JvmStatic
        fun displayModes() = LibraryDisplayMode.values.toList()
    }
}
