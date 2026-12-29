package reikai.domain.chapter

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.library.StoredType
import kotlin.time.Instant

class RemoteRefreshTest {
    private val old = RemoteEvidence(5, "/a", "V1 Ch. 5", 5.0, listOf("A"), false, null, emptySet())
    private val missing = SyncedChapter(old.id, old.url)
    private val next = ReleaseCandidate("https://reader.test/a", old.name, old.number, old.groups)
    private val listing = RemoteListing(
        StoredType.MANGA,
        1,
        "source",
        "https://reader.test/title",
        true,
        listOf(missing),
        listOf(next),
    )

    @Test
    fun `a novel move carries the page along with the new listing order`() {
        val updated = listing.copy(type = StoredType.NOVELS, arrivals = listOf(next.copy(order = 12, page = "2")))
        planRemoteRefresh(updated, listOf(old)).moves shouldBe listOf(RemoteMove(5, "/a", next.url, 12, "2"))
    }

    @Test
    fun `a lossless change for the same title preserves the release id`() {
        val plan = planRemoteRefresh(listing, listOf(old))
        plan.moves shouldBe listOf(RemoteMove(5, "/a", next.url))
        plan.retain.shouldBeEmpty()
        plan.blocked.shouldBeEmpty()
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "https://reader.test/b",
            "https://other.test/a",
            "https://reader.test/a/",
            "https://reader.test/a#part",
            "https://reader.test/a?lang=fr",
            "https://reader.test:8080/a",
            "http://reader.test/a",
            "https://www.reader.test/a",
            "not a URL",
        ],
    )
    fun `title credit and number cannot turn a different address into a move`(url: String) {
        val plan = planRemoteRefresh(listing.copy(arrivals = listOf(next.copy(url = url))), listOf(old))
        plan.moves.shouldBeEmpty()
        plan.retain shouldBe listOf(missing)
        plan.keepUnread shouldBe setOf(url)
        plan.blocked.shouldBeEmpty()
    }

    @Test
    fun `a read duplicate cannot mark an uncertain replacement`() {
        val incoming = next.copy(url = "/new")
        val plan = planRemoteRefresh(listing.copy(arrivals = listOf(incoming)), listOf(old))
        val chapter = ArrivingChapter(5.0, name = old.name, allowDuplicate = incoming.url !in plan.keepUnread)
        val arrival = chapterArrivals(
            listOf(chapter),
            listOf(StoredChapter(5.0, true, old.name)),
            true,
            Instant.fromEpochMilliseconds(40),
        )
        arrival.single().read shouldBe false
    }

    @Test
    fun `a former address alone cannot reactivate a retained row`() {
        val retained = old.copy(aliases = setOf("/new"), unavailableAt = 90, confirmed = true)
        val input = listing.copy(missing = emptyList(), arrivals = listOf(next.copy(url = "/new")))
        val plan = planRemoteRefresh(input, listOf(retained))
        plan.moves.shouldBeEmpty()
        plan.blocked shouldBe setOf("/new")
    }

    @Test
    fun `the same release can return to its old equivalent spelling`() {
        val previous = old.copy(url = next.url, aliases = setOf(old.url))
        val input = listing.copy(
            missing = listOf(SyncedChapter(previous.id, previous.url)),
            arrivals = listOf(next.copy(url = old.url)),
        )
        val plan = planRemoteRefresh(input, listOf(previous))
        plan.moves shouldBe listOf(RemoteMove(old.id, next.url, old.url))
        plan.blocked.shouldBeEmpty()
    }

    @Test
    fun `an alias of another release vetoes an otherwise valid spelling change in either order`() {
        val other = old.copy(id = 6, url = "/other", aliases = setOf("https://READER.test:443/a"))
        for (known in listOf(listOf(old, other), listOf(other, old))) {
            val plan = planRemoteRefresh(listing, known)
            plan.moves.shouldBeEmpty()
            plan.blocked shouldBe setOf(next.url)
        }
    }

    @Test
    fun `a disputed old address cannot suppress the separate release next to it`() {
        val prior = old.copy(aliases = setOf("/taken"))
        val input = listing.copy(
            missing = emptyList(),
            arrivals = listOf(next.copy(url = "/taken"), next.copy(url = "/new", number = 6.0)),
        )
        val plan = planRemoteRefresh(input, listOf(prior))
        plan.moves.shouldBeEmpty()
        plan.blocked shouldBe setOf("/taken")
        plan.keepUnread.shouldBeEmpty()
    }

    @Test
    fun `one ambiguous address does not swallow unrelated new chapters`() {
        val alternate = old.copy(id = 6, unavailableAt = 70, confirmed = true)
        val release = next.copy(url = "/chapter-6", number = 6.0)
        val plan = planRemoteRefresh(listing.copy(arrivals = listOf(next, release)), listOf(old, alternate))
        plan.blocked shouldBe setOf(next.url)
        plan.retain shouldBe listOf(missing)
        plan.moves.shouldBeEmpty()
        plan.keepUnread shouldBe setOf(next.url)
    }

    @Test
    fun `one predecessor cannot supply two destinations`() {
        val other = next.copy(url = "https://READER.test:443/a")
        val plan = planRemoteRefresh(listing.copy(arrivals = listOf(next, other)), listOf(old))
        plan.blocked shouldBe setOf(next.url, other.url)
        plan.moves.shouldBeEmpty()
    }

    @Test
    fun `an active source URL that was also listed is never a donor`() {
        val plan = planRemoteRefresh(listing.copy(missing = emptyList()), listOf(old))
        plan.blocked shouldBe setOf(next.url)
        plan.moves.shouldBeEmpty()
    }

    @Test
    fun `changing translator at the same address requires review`() {
        val plan = planRemoteRefresh(listing, listOf(old.copy(groups = listOf("B"))))
        plan.moves.shouldBeEmpty()
        plan.blocked shouldBe setOf(next.url)
    }

    @Test
    fun `an absent label cannot override a conflicting volume even after manual correction`() {
        val plan = planRemoteRefresh(listing, listOf(old.copy(corrected = true, name = "V2 Ch. 5")))
        plan.moves.shouldBeEmpty()
        plan.blocked shouldBe setOf(next.url)
    }

    @Test
    fun `a confirmed chapter can return at the identical address`() {
        val returning = listing.copy(missing = emptyList(), arrivals = listOf(next.copy(url = old.url)))
        val plan = planRemoteRefresh(returning, listOf(old.copy(unavailableAt = 70, confirmed = true)))
        plan.moves shouldBe listOf(RemoteMove(old.id, old.url, old.url))
    }

    @Test
    fun `a timestamp restored from backup cannot authorize a return`() {
        val returning = listing.copy(missing = emptyList(), arrivals = listOf(next.copy(url = old.url)))
        val plan = planRemoteRefresh(returning, listOf(old.copy(unavailableAt = 70)))
        plan.moves.shouldBeEmpty()
        plan.blocked shouldBe setOf(old.url)
    }

    @Test
    fun `a partially visited source cannot prove absence or a returning release`() {
        val partial = listing.copy(complete = false, missing = emptyList())
        val plan = planRemoteRefresh(partial, listOf(old.copy(unavailableAt = 70, confirmed = true)))
        plan.moves.shouldBeEmpty()
        plan.blocked shouldBe setOf(next.url)
        shouldThrow<ChapterRefreshDeferred> { planRemoteRefresh(listing.copy(complete = false), listOf(old)) }
    }

    @Test
    fun `an old refresh cannot move a chapter whose address changed since the read`() {
        shouldThrow<ChapterRefreshDeferred> { planRemoteRefresh(listing, listOf(old.copy(url = "/other"))) }
    }

    @Test
    fun `a disputed active address never supplies a second arrival`() {
        val plan = planRemoteRefresh(listing.copy(disputed = setOf(old.url)), listOf(old))
        plan.moves.shouldBeEmpty()
        plan.blocked shouldBe setOf(old.url, next.url)
        plan.retain shouldBe listOf(missing)
    }
}
