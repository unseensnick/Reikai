package eu.kanade.domain.manga.model

import eu.kanade.tachiyomi.source.model.UpdateStrategy
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga

/** A source may answer a chapters-only update with the very copy it was given, which is then stored. */
class MangaToSMangaTest {

    @Test
    fun `a fetch-once series stays fetch-once`() {
        Manga.create().copy(url = "/a", title = "A", updateStrategy = UpdateStrategy.ONLY_FETCH_ONCE)
            .toSManga().update_strategy shouldBe UpdateStrategy.ONLY_FETCH_ONCE
    }
}
