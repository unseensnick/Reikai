package reikai.novel.source

import androidx.paging.PagingConfig
import androidx.paging.PagingSource
import androidx.paging.PagingState
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import reikai.novel.host.LnPluginHost
import reikai.novel.host.LnPluginInfo
import reikai.novel.host.NovelItem

/** What an LNReader plugin receives when a listing is paged, since its filters and Latest share one options object. */
class LnPluginSourceBrowseTest {

    private val options = slot<String>()
    private val host = mockk<LnPluginHost> {
        coEvery { popularNovels(any(), any(), capture(options)) } returns emptyList()
    }

    private fun source(filters: JsonObject?) = LnPluginSource(
        host,
        LnPluginInfo(id = "p", name = "P", filters = filters),
    )

    private fun sentOptions() = Json.parseToJsonElement(options.captured).jsonObject

    @Test
    fun `Latest reaches a plugin that declares no filters`() = runTest {
        val _ = source(filters = null).browse(NovelListing.Latest, page = 1, filters = null)

        sentOptions()["showLatestNovels"]!!.jsonPrimitive.boolean shouldBe true
    }

    @Test
    fun `the reader's pick reaches the plugin in place of the default`() = runTest {
        val schema = JsonObject(mapOf("sort" to JsonObject(mapOf("value" to JsonPrimitive("new")))))

        val _ = source(schema).browse(
            NovelListing.Popular,
            page = 1,
            filters = NovelFilterState.LnValues(mapOf("sort" to JsonPrimitive("rating"))),
        )

        sentOptions()["filters"]!!.jsonObject["sort"]!!.jsonObject["value"] shouldBe JsonPrimitive("rating")
    }

    @Test
    fun `no pick sends the plugin's own default`() = runTest {
        val schema = JsonObject(mapOf("sort" to JsonObject(mapOf("value" to JsonPrimitive("new")))))

        val _ = source(schema).browse(NovelListing.Popular, page = 1, filters = null)

        sentOptions()["filters"]!!.jsonObject["sort"]!!.jsonObject["value"] shouldBe JsonPrimitive("new")
    }

    @Test
    fun `an empty schema declares no filters`() {
        source(JsonObject(emptyMap())).filters shouldBe null
    }

    // The format cannot say a page is the last, and some plugins answer past the end with a repeat.
    // Coming back from the WebView refreshes the list, which used to start it at the page after the one on screen.
    @Test
    fun `a refresh starts the catalogue again at its first page`() = runTest {
        val host = mockk<LnPluginHost> {
            coEvery { popularNovels(any(), any(), any()) } returns listOf(NovelItem("a", "a"))
        }
        val source = LnPluginSource(host, LnPluginInfo(id = "p", name = "P"))
        val pager = NovelListingPagingSource(source, NovelListing.Popular, null)
        val shown = pager.load(PagingSource.LoadParams.Refresh(null, 20, false)) as PagingSource.LoadResult.Page

        shown.nextKey shouldBe 2L
        pager.getRefreshKey(PagingState(listOf(shown), 0, PagingConfig(20), 0)) shouldBe null
    }

    @Test
    fun `a plugin repeating its last page ends the listing`() = runTest {
        val repeating = mockk<LnPluginHost> {
            coEvery { popularNovels(any(), any(), any()) } returns listOf(NovelItem("a", "a"))
        }
        val pager =
            NovelListingPagingSource(
                LnPluginSource(repeating, LnPluginInfo(id = "p", name = "P")),
                NovelListing.Popular,
                null,
            )
        pager.load(PagingSource.LoadParams.Refresh(key = null, loadSize = 20, placeholdersEnabled = false))

        val result = pager.load(PagingSource.LoadParams.Append(key = 2L, loadSize = 20, placeholdersEnabled = false))

        (result as PagingSource.LoadResult.Page).nextKey shouldBe null
    }
}
