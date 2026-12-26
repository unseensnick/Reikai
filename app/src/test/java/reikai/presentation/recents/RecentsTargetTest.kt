package reikai.presentation.recents

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.entry.EntryId
import reikai.domain.merge.ChapterUnit
import reikai.domain.merge.GroupMarks

/**
 * The read lane's target rule, and the added lane's. They are one function each rather than one per
 * provider precisely because the two content types drifted on a shared predicate once already (the
 * "started" filter's negated branch), so both sides call these and only the chapter fetch stays per
 * type. A chapter another source of the group already read arrives here as read.
 */
class RecentsTargetTest {

    private fun chapter(id: Long, read: Boolean = false) = RecentsChapter(id = id, read = read)

    @Test
    fun `resume reopens the recorded chapter while it is unfinished`() {
        val chapters = listOf(chapter(1, read = true), chapter(2), chapter(3))

        resumeInGroup(chapters, recordedId = 2) shouldBe 2L
    }

    @Test
    fun `a finished recorded chapter moves on to the next unread`() {
        val chapters = listOf(chapter(1, read = true), chapter(2, read = true), chapter(3))

        resumeInGroup(chapters, recordedId = 2) shouldBe 3L
    }

    @Test
    fun `resume skips a chapter another source of the group already read`() {
        val chapters = listOf(chapter(1, read = true), chapter(2, read = true), chapter(3, read = true), chapter(4))

        resumeInGroup(chapters, recordedId = 2) shouldBe 4L
    }

    @Test
    fun `a finished recorded chapter goes back to a backlog left behind it`() {
        val chapters = listOf(chapter(1), chapter(2, read = true), chapter(3))

        resumeInGroup(chapters, recordedId = 2) shouldBe 1L
    }

    @Test
    fun `the newest chapter finished still resumes when earlier ones are unread`() {
        // Caught up on the newest with a backlog behind it. The forward-only answer was null, which is
        // a row the caught-up filter keeps and a tap cannot open.
        val chapters = listOf(chapter(1), chapter(2), chapter(3, read = true))

        resumeInGroup(chapters, recordedId = 3) shouldBe 1L
    }

    @Test
    fun `a newly added row opens the group's first unread`() = runTest {
        addedTarget(listOf(chapter(1, read = true), chapter(2))) { listOf(chapter(9)) } shouldBe 2L
    }

    @Test
    fun `a newly added row falls back to the entry's own chapters when the group has none unread`() = runTest {
        addedTarget(listOf(chapter(1, read = true))) { listOf(chapter(8, read = true), chapter(9)) } shouldBe 9L
    }

    /**
     * Source A leads the stitch with chapters 1 and 2, both read. Source B's copies of them, 11 and 12,
     * are unread and dropped from the group list; B's 14 is a chapter the stitch places nowhere.
     */
    private data class Copy(val id: Long, val read: Boolean, val bookmark: Boolean = false)

    private val pooled = listOf(Copy(1, true), Copy(2, true), Copy(11, false), Copy(12, false), Copy(14, false))
    private val stitch = listOf(
        ChapterUnit(1L, 0, 0),
        ChapterUnit(11L, 0, 1),
        ChapterUnit(2L, 1, 0),
        ChapterUnit(12L, 1, 1),
    )

    private fun forRules(chapters: List<Copy>) = recentsChapters(
        chapters = chapters,
        marks = GroupMarks.of(pooled, pooled, stitch, { it.id }, { it.read }, { it.bookmark }),
        id = { it.id },
        read = { it.read },
        isHidden = { false },
    )

    // Chapters 1 and 2 unread, resolved the way both providers resolve a row, with [hidden] hidden.
    private val unreadPair = listOf(Copy(1, false), Copy(2, false))

    private suspend fun resolveHiding(lane: RecentsLane, group: List<Copy>, vararg hidden: Long) =
        resolve(lane, group = group, pooled = group, isHidden = { it.id in hidden })?.chapterId

    @Test
    fun `a newly added row passes over a hidden chapter`() = runTest {
        resolveHiding(RecentsLane.Added, unreadPair, 1) shouldBe 2L
    }

    @Test
    fun `a finished recorded chapter moves on past a hidden one`() = runTest {
        val read = RecentsLane.Read(ChapterRef(EntryId.Manga(1), 0))

        resolveHiding(read, listOf(Copy(0, true)) + unreadPair, 1) shouldBe 2L
    }

    @Test
    fun `a hidden chapter still opens when every unread chapter is hidden`() = runTest {
        resolveHiding(RecentsLane.Added, unreadPair, 1, 2) shouldBe 1L
    }

    @Test
    fun `a newly added row's own-source fallback skips a copy the group read on another source`() = runTest {
        val groupList = forRules(pooled.take(2))

        addedTarget(groupList) { forRules(pooled.drop(2)) } shouldBe 14L
    }

    @Test
    fun `a recorded copy the stitch dropped moves on when the group read it on another source`() = runTest {
        val groupList = forRules(pooled.take(2))

        resumeTarget(groupList, recordedId = 11) { forRules(pooled.drop(2)) } shouldBe 14L
    }

    @Test
    fun `a newly added row does not fetch its own chapters while the group can answer`() = runTest {
        var fetched = false

        val _ = addedTarget(listOf(chapter(1))) { listOf(chapter(9)).also { fetched = true } }

        fetched shouldBe false
    }

    private suspend fun resolve(
        lane: RecentsLane,
        group: List<Copy>,
        pooled: List<Copy> = this.pooled,
        ownSource: List<Copy> = emptyList(),
        isHidden: (Copy) -> Boolean = { false },
    ) = resolveRecentsTarget(
        lane = lane,
        group = group,
        pooled = pooled,
        stitch = stitch,
        ownSource = { ownSource },
        id = { it.id },
        read = { it.read },
        bookmark = { it.bookmark },
        isHidden = isHidden,
    )

    private fun updated(chapterId: Long) = RecentsLane.Updated(ChapterRef(EntryId.Manga(1), chapterId))

    @Test
    fun `an own-source chapter the rule names is projected into the row's chapters`() = runTest {
        val target = resolve(RecentsLane.Added, group = pooled.take(2), ownSource = pooled.drop(2))

        target?.chapters?.get(target.chapterId) shouldBe Copy(14, false)
    }

    @Test
    fun `a chapter read on another source is flagged`() = runTest {
        resolve(updated(11), group = listOf(Copy(11, false)))?.marks?.isRead(11L, ownRead = false) shouldBe true
    }

    @Test
    fun `a chapter bookmarked on another source is flagged`() = runTest {
        val pooled = listOf(Copy(1, false, bookmark = true), Copy(11, false))

        resolve(updated(11), group = listOf(Copy(11, false)), pooled = pooled)
            ?.marks?.isBookmarked(11L, ownBookmark = false) shouldBe true
    }

    @Test
    fun `a lane whose rule finds nothing resolves no target`() = runTest {
        resolve(RecentsLane.Added, group = pooled.take(2)) shouldBe null
    }

    @Test
    fun `the first unread of a group is the oldest one left`() {
        val chapters = listOf(chapter(1, read = true), chapter(2), chapter(3))

        firstUnreadOf(chapters) shouldBe 2L
    }

    @Test
    fun `a group with nothing left to read offers no first unread`() {
        firstUnreadOf(listOf(chapter(1, read = true))) shouldBe null
    }

    @Test
    fun `a fully read group has nothing to resume`() {
        val chapters = listOf(chapter(1, read = true), chapter(2, read = true))

        resumeInGroup(chapters, recordedId = 1) shouldBe null
    }

    @Test
    fun `a recorded chapter the group list does not hold defers to its own source`() {
        val chapters = listOf(chapter(1), chapter(2))

        resumeInGroup(chapters, recordedId = 99) shouldBe null
    }

    @Test
    fun `a recorded chapter missing from the group resumes from the entry's own source`() = runTest {
        val group = listOf(chapter(1, read = true), chapter(2))
        val ownSource = listOf(chapter(9), chapter(2))

        resumeTarget(group, recordedId = 9) { ownSource } shouldBe 9L
    }

    @Test
    fun `a finished recorded copy moves on to a chapter only another source has`() = runTest {
        val group = listOf(chapter(1, read = true), chapter(2), chapter(3))
        val ownSource = listOf(chapter(11, read = true), chapter(13))

        resumeTarget(group, recordedId = 11) { ownSource } shouldBe 2L
    }

    @Test
    fun `a recorded chapter neither list holds still opens the oldest unread`() = runTest {
        val group = listOf(chapter(1, read = true), chapter(2))

        resumeTarget(group, recordedId = 99) { emptyList() } shouldBe 2L
    }

    @Test
    fun `nothing unread anywhere resolves no target at all`() = runTest {
        val group = listOf(chapter(1, read = true))

        resumeTarget(group, recordedId = 1) { emptyList() } shouldBe null
    }

    @Test
    fun `the entry's own source is not fetched while the group can answer`() = runTest {
        var fetched = false
        val group = listOf(chapter(1, read = true), chapter(2))

        val _ = resumeTarget(group, recordedId = 2) {
            fetched = true
            emptyList()
        }

        fetched shouldBe false
    }
}
