package exh.md

import android.content.SharedPreferences
import eu.kanade.tachiyomi.source.model.SManga
import exh.md.dto.MangaAttributesDto
import exh.md.dto.MangaDto
import exh.md.handlers.ApiMangaParser
import exh.md.handlers.fillGaps
import exh.md.utils.MdPreferredTitle
import exh.md.utils.MdUtil
import exh.metadata.metadata.MangaDexSearchMetadata
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class MangaDexDetailsTest {

    private fun attributes(tags: String = "[]") = """
        {"title":{"ja":"主"},"altTitles":[{"en":"English"},{"ja-ro":"Shu"}],"description":{"en":"From the site"},
        "links":{"al":"30","kt":"a-slug"},"originalLanguage":"ja","lastVolume":null,"lastChapter":"19.5",
        "contentRating":"suggestive","publicationDemographic":"shoujo","status":"ongoing","year":null,"tags":$tags}
    """

    @Test
    fun `the extension's details stand, and the site adds only what they have no field for`() {
        val tags = """[{"id":"t","attributes":{"name":{"en":"Action"}}}]"""
        val site = MdUtil.jsonParser.decodeFromString<MangaDto>(
            """{"result":"ok","data":{"id":"uuid","type":"manga","attributes":${attributes(
                tags,
            )},"relationships":[]}}""",
        )
        val base = SManga.create().apply {
            url = "/manga/uuid"
            title = "Romanized by the setting"
            description = "From the extension"
            thumbnail_url = "cover.512.jpg"
            status = SManga.COMPLETED
            altTitles = listOf("Other")
            externalLinks = listOf(SManga.ExternalLink("Shop", "https://example.com"))
        }

        val metadata = MangaDexSearchMetadata()
        ApiMangaParser("en").parseIntoMetadata(metadata, site, base)
        val shown = metadata.createMangaInfo(base)

        listOf(shown.title, shown.description, shown.thumbnail_url, shown.status, shown.altTitles) shouldBe
            listOf(base.title, base.description, base.thumbnail_url, base.status, base.altTitles)
        shown.externalLinks.map { it.label } shouldBe listOf("Shop")
        metadata.tags.map { it.namespace to it.name } shouldBe
            listOf("Demographic" to "Shoujo", "Content Rating" to "Suggestive", "Tags" to "Action")
        listOf(metadata.anilistId, metadata.lastChapterNumber) shouldBe listOf("30", 19)
    }

    @Test
    fun `an extension from before the new details gets them from the site, and one that sends them keeps its own`() {
        val site = MdUtil.jsonParser.decodeFromString<MangaAttributesDto>(attributes())
        val older = SManga.create().also(site::fillGaps)
        val newer = SManga.create().apply { trackers = mapOf(SManga.Tracker.AniList to "own") }.also(site::fillGaps)

        older.trackers shouldBe mapOf(SManga.Tracker.AniList to "30")
        older.contentRating shouldBe SManga.ContentRating.Teen
        newer.trackers shouldBe mapOf(SManga.Tracker.AniList to "own")
    }

    @ParameterizedTest
    @CsvSource("extension,true,English", "romanized,true,Shu", "main,true,主", ",true,English", ",false,主")
    fun `a followed title is named as the extension's setting says`(list: String?, switch: Boolean, title: String) {
        val preferences = mockk<SharedPreferences> {
            every { getString("preferredTitle_en", null) } returns list
            every { getBoolean("preferExtensionLangTitle_en", true) } returns switch
        }
        val json = MdUtil.jsonParser.decodeFromString<MangaAttributesDto>(attributes())

        MdUtil.getTitleFromManga(json, "en", MdPreferredTitle.of(preferences, "en")) shouldBe title
    }
}
