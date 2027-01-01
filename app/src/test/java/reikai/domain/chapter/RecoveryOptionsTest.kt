package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.domain.entry.EntryId
import reikai.domain.entry.storedType
import reikai.domain.library.ContentType
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.core.common.preference.Preference

class RecoveryOptionsTest {
    private val manga = EntryId.Manga(1)
    private val novel = EntryId.Novel(1)
    private val all = RecoveryAlert.entries.toSet()
    private val unavailable = setOf(RecoveryAlert.UNAVAILABLE)
    private val balanced = unavailable + RecoveryAlert.DISPUTED

    private val store = EmittingPreferenceStore()
    private val settings = RecoveryPreferences(store)

    private fun allowed(entry: EntryId) = settings.alerts(entry, incognito = false, shown = ContentType.ALL)

    @Test
    fun `defaults repair quietly and keep inactive chapters for thirty days`() {
        settings.days() shouldBe 30
        settings.reviewMoves() shouldBe false
        settings.read(null).level shouldBe RecoveryLevel.BALANCED
        settings.read(manga).level shouldBe RecoveryLevel.INHERIT
        allowed(manga) shouldBe balanced
        allowed(novel) shouldBe balanced
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 7, 30, 90])
    fun `title overrides cannot change review or retention`(days: Int) {
        settings.save(null, RecoveryChoices(RecoveryLevel.INFORMATIVE, retention = days, review = true))
        settings.save(novel, RecoveryChoices(RecoveryLevel.QUIET))
        settings.days() shouldBe days
        settings.reviewMoves() shouldBe true
        allowed(novel) shouldBe emptySet()
        allowed(manga) shouldBe all
    }

    @Test
    fun `bad backup values cannot select immediate cleanup or announce private events`() {
        val backup = EmittingPreferenceStore()
        backup.getInt("chapter_recovery_days").set(-1)
        backup.getStringSet("chapter_recovery_alerts").set(setOf("UNKNOWN"))
        val restored = RecoveryPreferences(backup)
        restored.days() shouldBe 30
        restored.read(null).level shouldBe RecoveryLevel.BALANCED
    }

    @Test
    fun `overrides are local typed keys and return to the latest global setting`() {
        settings.save(null, RecoveryChoices(RecoveryLevel.QUIET))
        settings.save(manga, RecoveryChoices(RecoveryLevel.CUSTOM, unavailable))
        allowed(manga) shouldBe unavailable
        allowed(novel) shouldBe emptySet()
        val local = store.getAll().keys.filter { Preference.isAppState(it) }
        local.size shouldBe 2
        settings.save(null, RecoveryChoices(RecoveryLevel.INFORMATIVE))
        allowed(manga) shouldBe unavailable
        allowed(novel) shouldBe all
        settings.save(manga, RecoveryChoices(RecoveryLevel.INHERIT))
        allowed(manga) shouldBe all
        local.none { store.getStringSet(it).isSet() } shouldBe true
    }

    /** The database hands a deleted title's id to the next title added. */
    @Test
    fun `a deleted title's choices do not wait for the next title with its id`() = runTest {
        settings.save(manga, RecoveryChoices(RecoveryLevel.QUIET))
        settings.save(novel, RecoveryChoices(RecoveryLevel.QUIET))
        settings.hold(manga.storedType, manga.rawId, emptySet(), listOf(HeldMove(1, 2, 0, 3)))

        settings.forgetDeleted(manga.storedType) { emptyList() }
        settings.forgetDeleted(novel.storedType) { it }

        settings.read(manga).level shouldBe RecoveryLevel.INHERIT
        settings.held(manga.storedType, manga.rawId) shouldBe emptyList()
        settings.read(novel).level shouldBe RecoveryLevel.QUIET
    }

    @Test
    fun `custom choices preserve each subset including none`() {
        for (mask in 0..7) {
            val events = all.filterTo(mutableSetOf()) { mask and (1 shl it.ordinal) != 0 }
            settings.save(null, RecoveryChoices(RecoveryLevel.CUSTOM, events))
            allowed(manga) shouldBe events
            settings.save(novel, RecoveryChoices(RecoveryLevel.CUSTOM, all - events))
            allowed(novel) shouldBe all - events
        }
    }

    @Test
    fun `incognito and excluded content always win over explicit requests`() {
        settings.save(novel, RecoveryChoices(RecoveryLevel.INFORMATIVE))
        settings.alerts(novel, true, ContentType.ALL) shouldBe emptySet()
        settings.alerts(novel, false, ContentType.MANGA) shouldBe emptySet()
        settings.alerts(manga, false, ContentType.NOVELS) shouldBe emptySet()
        settings.alerts(novel, false, ContentType.NOVELS) shouldBe all
    }

    @Test
    fun `one delayed summary counts titles independently and suppresses retries`() {
        val digest = RecoveryDigest()
        digest.add(manga, emptySet(), 0) shouldBe false
        digest.add(manga, unavailable, 1) shouldBe true
        digest.add(novel, balanced, 2) shouldBe false
        digest.add(manga, unavailable, 3) shouldBe false
        digest.summary(::allowed) shouldBe mapOf(RecoveryAlert.UNAVAILABLE to 2, RecoveryAlert.DISPUTED to 1)
        digest.add(manga, unavailable, 4) shouldBe false
        digest.add(manga, balanced, 5) shouldBe true
        digest.summary(::allowed) shouldBe mapOf(RecoveryAlert.UNAVAILABLE to 2, RecoveryAlert.DISPUTED to 2)
        digest.add(manga, unavailable, 15 * 60_000L + 5) shouldBe true
        digest.summary(::allowed) shouldBe mapOf(RecoveryAlert.UNAVAILABLE to 1)
    }

    @Test
    fun `turning alerts off while the summary waits suppresses delivery`() {
        val digest = RecoveryDigest()
        digest.add(novel, balanced, 0) shouldBe true
        settings.save(novel, RecoveryChoices(RecoveryLevel.QUIET))
        digest.summary(::allowed) shouldBe emptyMap()
    }
}
