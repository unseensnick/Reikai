package reikai.data.track

import eu.kanade.tachiyomi.data.track.EnhancedTracker
import eu.kanade.tachiyomi.source.Source
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test

class EnhancedSourceTest {

    @Test
    fun `enhanced trackers recognize each supported server by id even when the class changes`() {
        val manager = trackerTestManager()
        val accepted = mapOf<EnhancedTracker, List<Long>>(
            manager.komga to listOf(4508733312114627536L, 8074481155021144106L, 5132811728275817394L),
            manager.kavita to listOf(7266875667263635239L, 3764816291200082561L, 778637366235559582L),
            manager.suwayomi to listOf(3100117499901280806L),
        )
        for (sourceId in accepted.values.flatten() + 999L) {
            val source = mockk<Source> { every { id } returns sourceId }
            for ((tracker, ids) in accepted) {
                tracker.accept(source) shouldBe (sourceId in ids)
            }
        }
    }
}
