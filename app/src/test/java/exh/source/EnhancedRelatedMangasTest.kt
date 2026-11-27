package exh.source

import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import exh.pref.DelegateSourcePreferences
import io.kotest.matchers.shouldBe
import io.mockk.every
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reikai.data.track.installTrackerTestGraph
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore.InMemoryPreference
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope

/** An enhanced source shows the related titles its extension provides, whether delegation is on or off. */
class EnhancedRelatedMangasTest {

    private var replaced: InjektScope? = null

    @AfterEach
    fun tearDown() {
        replaced?.let { Injekt = it }
    }

    @ParameterizedTest(name = "delegation on: {0}")
    @ValueSource(booleans = [true, false])
    fun `the extension's related titles reach the related list`(delegation: Boolean) = runTest {
        val store = InMemoryPreferenceStore(sequenceOf(InMemoryPreference("eh_delegate_sources", delegation, true)))
        replaced = installTrackerTestGraph(preferences = store) {
            every { delegateSourcePreferences } returns DelegateSourcePreferences(store)
        }
        val extension = RelatedExtension()
        val source = EnhancedHttpSource(extension, Delegate(extension))
        val pushed = mutableListOf<String>()

        source.getRelatedMangaList(SManga.create().apply { title = "Title" }, {}) { (_, mangas), _ ->
            mangas.mapTo(pushed) { it.title }
        }

        pushed shouldBe listOf("Related")
    }

    private class Delegate(delegate: HttpSource) : DelegatedHttpSource(delegate) {
        override val lang = "en"
    }

    /** Provides one related title and opts out of the keyword search, which it cannot answer. */
    private class RelatedExtension : HttpSource() {
        override val name = "Extension"
        override val baseUrl = "https://example.org"
        override val lang = "en"
        override val supportsLatest = false
        override val disableRelatedMangasBySearch = true

        override suspend fun fetchRelatedMangaList(manga: SManga) = listOf(SManga.create().apply { title = "Related" })
    }
}
