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

        val hiding = launchChangeHidden(hidden) {
            lookup.await()
            it + setOf("a", "b")
        }
        val showing = launchChangeHidden(hidden) { it - "a" }
        testScheduler.advanceUntilIdle()
        lookup.complete(Unit)
        hiding.join()
        showing.join()

        hidden.get() shouldBe setOf("b")
    }
}
