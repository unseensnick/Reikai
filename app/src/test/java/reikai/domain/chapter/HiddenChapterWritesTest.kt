package reikai.domain.chapter

import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import reikai.domain.manga.MangaPreferences
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.util.resetVirtualDispatchers
import reikai.util.virtualDispatchers
import tachiyomi.core.common.preference.Preference

class HiddenChapterWritesTest {

    private val dispatcher = StandardTestDispatcher()

    @BeforeEach
    fun setUp() {
        virtualDispatchers(dispatcher)
    }

    @AfterEach
    fun tearDown() = resetVirtualDispatchers()

    /** Hiding looks its copies up first, which takes longer the first time. */
    @Test
    fun `a chapter unhidden while its hiding still looks up copies ends up shown`() = runTest(dispatcher) {
        val hidden = MangaPreferences(EmittingPreferenceStore()).hiddenChapters()
        val lookup = CompletableDeferred<Unit>()

        val hiding = launchChangeHidden(
            hidden,
            keys = {
                lookup.await()
                setOf("a", "b")
            },
        ) { all, keys -> all + keys }
        val showing = launchChangeHidden(hidden, keys = { setOf("a") }) { all, keys -> all - keys }
        testScheduler.advanceUntilIdle()
        lookup.complete(Unit)
        hiding.join()
        showing.join()

        hidden.get() shouldBe setOf("b")
    }

    /** The stitch a restitch stores next is on disk at once, so the set must not still be on its way there. */
    @Test
    fun `the set is on disk when a restitch's write returns`() = runTest(dispatcher) {
        val inner = MangaPreferences(EmittingPreferenceStore()).hiddenChapters()
        val onDisk = mutableListOf<Set<String>>()
        val hidden = object : Preference<Set<String>> by inner {
            override fun setNow(value: Set<String>) {
                onDisk += value
            }
        }

        hidden.rewriteHidden { it + "a" }

        onDisk shouldBe listOf(setOf("a"))
    }

    /** Hiding a chapter of a stale group restitches it first, and both write the set. */
    @Test
    fun `a restitch inside a lookup writes the set and the change follows it`() = runTest(dispatcher) {
        val hidden = MangaPreferences(EmittingPreferenceStore()).hiddenChapters()
        hidden.set(setOf("joined"))

        launchChangeHidden(
            hidden,
            keys = {
                hidden.rewriteHidden { it - "joined" }
                setOf("a")
            },
        ) { all, keys -> all + keys }.join()

        hidden.get() shouldBe setOf("a")
    }
}
