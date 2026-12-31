package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.chapter.ReleaseRow
import reikai.domain.library.StoredType
import reikai.domain.manga.MangaPreferences
import reikai.domain.merge.MergeScope
import reikai.domain.novel.NovelPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import kotlin.time.Instant

class HiddenReleaseTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = EmittingPreferenceStore()
    private val manga = MangaPreferences(store)
    private val novels = NovelPreferences(store)
    private val carry = HiddenChapterCarry(manga, novels)

    @BeforeEach
    fun setUp() {
        virtualDispatchers(dispatcher)
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    private fun hidden(type: StoredType) = when (type) {
        StoredType.MANGA -> manga.hiddenChapters()
        StoredType.NOVELS -> novels.hiddenChapters()
    }

    private fun shown(type: StoredType, row: ReleaseRow): Boolean {
        val hidden = hidden(type).get().hiddenRows(
            MergeScope.Source,
            listOf(row),
            emptyList(),
            ReleaseRow::id,
            { hiddenChapterKey(it.source, it.url) },
        ) { Instant.fromEpochMilliseconds(1L) }
        return !hidden(row)
    }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `reusing a hidden link shows the new chapter and returning the old one restores its hide`(type: StoredType) =
        runTest(dispatcher) {
            val marked = setOf("7|/latest", "at:100|7|/latest", "9|/latest")
            hidden(type).set(marked)
            val held = old.copy(since = 10L, key = "r:45")
            carry.reconcile(type, listOf(old)) { listOf(held, next) }
            shown(type, next) shouldBe true
            carry.sourceMarks(type)(next.source, next.url) shouldBe false
            carry.parked(type, held) shouldBe true
            carry.sourceMarks(type)("9", next.url) shouldBe true

            val back = held.copy(since = null)
            carry.reconcile(type, listOf(held, next)) { listOf(back, next.copy(since = 20L)) }
            hidden(type).get() shouldBe marked
            shown(type, back) shouldBe false
            carry.parked(type, back) shouldBe false
        }

    @ParameterizedTest
    @EnumSource(StoredType::class)
    fun `manual link and undo keep the two hidden choices and times independent`(type: StoredType) =
        runTest(dispatcher) {
            hidden(type).set(setOf("7|/latest", "at:100|7|/latest"))
            val held = old.copy(since = 10L, key = "r:45")
            carry.reconcile(type, listOf(old)) { listOf(held, next) }
            hidden(type).changeHidden { it.hiding(setOf("7|/latest"), Instant.fromEpochMilliseconds(200L)) }
            val linked = held.copy(since = null, url = "/archive/45")
            carry.reconcile(type, listOf(held, next)) { listOf(linked, next) }
            hidden(type).get() shouldBe setOf("7|/latest", "at:200|7|/latest", "7|/archive/45", "at:100|7|/archive/45")
            carry.reconcile(type, listOf(linked, next)) { listOf(held, next) }
            carry.parked(type, held) shouldBe true
            shown(type, next) shouldBe false
            carry.sourceMarks(type)("7", "/archive/45") shouldBe false
            hidden(type).changeHidden { it.unhiding(setOf("7|/latest")) }
            carry.reconcile(type, listOf(held, next)) { listOf(linked, next) }
            hidden(type).get() shouldBe setOf("7|/archive/45", "at:100|7|/archive/45")
        }

    private val old = ReleaseRow(
        id = 45, owner = 1, source = "7", titleUrl = "/book", title = "Book", url = "/latest",
        name = "Chapter 45", number = 45.0, groups = emptyList(), since = null, read = true,
        bookmark = false, progress = 0, key = null, recovery = null, confirmed = null,
        correction = null, marked = null, group = null, visits = 0, sessions = 0,
        decisions = 0, translated = 0, extra = 0, moves = 0, pending = 0,
    )
    private val next = old.copy(id = 46, name = "Chapter 46", number = 46.0, read = false, key = "r:46")
}
