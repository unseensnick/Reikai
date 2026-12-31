package exh.md

import eu.kanade.tachiyomi.source.model.SManga
import exh.md.dto.MangaAttributesDto
import exh.md.handlers.putDetails
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

class MangaDexDetailsTest {

    private val attributes = Json.decodeFromString<MangaAttributesDto>(
        """
        {"title":{"en":"T"},"altTitles":[{"en":"Other"},{"fr":"Autre"},{"en":"Other"}],"description":{},
        "links":{"al":"110731","kt":"a-slug","mu":"i0k1ez8","mal":"30"},"originalLanguage":"ja","lastVolume":null,
        "lastChapter":null,"contentRating":"suggestive","publicationDemographic":null,"status":null,"year":null,"tags":[]}
        """,
    )

    @Test
    fun `the site's own details carry its other titles, rating and tracker ids`() {
        val manga = SManga.create().also { attributes.putDetails(it, "all") }

        listOf(manga.altTitles, manga.originalLanguage, manga.contentRating) shouldBe
            listOf(listOf("Other", "Autre"), "ja", SManga.ContentRating.Teen)
        manga.trackers.keys shouldBe
            setOf(SManga.Tracker.AniList, SManga.Tracker.MyAnimeList, SManga.Tracker.MangaUpdates)
        manga.trackers[SManga.Tracker.MangaUpdates] shouldBe "i0k1ez8".toLong(36).toString()
    }
}
