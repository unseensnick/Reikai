package reikai.domain.merge

import eu.kanade.tachiyomi.source.Source
import exh.pref.DelegateSourcePreferences
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.ContentType
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.novel.source.NovelSource
import reikai.novel.source.NovelSourceManager
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.domain.source.service.SourceManager

@OptIn(ExperimentalCoroutinesApi::class)
class StitchInputChangesTest {

    private val memberships = MutableStateFlow<Map<Long, Long>>(mapOf(1L to 10L))
    private val repository = mockk<MergeGroupRepository> {
        every { getLibraryMembershipsAsFlow(any()) } returns memberships
    }
    private val preferences = ReikaiLibraryPreferences(EmittingPreferenceStore())
    private val installed = MutableStateFlow(listOf(source(1L)))
    private val delegate = DelegateSourcePreferences(EmittingPreferenceStore())
    private val mangaSources =
        mangaStitchSources(mockk<SourceManager> { every { sources } returns installed }, delegate)

    private fun source(sourceId: Long, language: String = "en") = mockk<Source> {
        every { id } returns sourceId
        every { lang } returns language
    }

    private fun preferSources(type: ContentType, reversed: Boolean) = when (type) {
        ContentType.MANGA -> preferences.preferredMangaSources.set(if (reversed) listOf(2L, 1L) else listOf(1L, 2L))
        else -> preferences.preferredNovelSources.set(if (reversed) listOf("b", "a") else listOf("a", "b"))
    }

    // Each type reconciles on its own preferred-source list, which the kernel picks by type. The same sources
    // in a new order still move the trunk, so the list starts populated and only its order changes.
    @ParameterizedTest
    @EnumSource(value = ContentType::class, names = ["MANGA", "NOVELS"])
    fun `reordering the preferred sources asks for a reconcile`(type: ContentType) = runTest {
        preferSources(type, reversed = false)
        var emissions = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            stitchInputChanges(type, repository, preferences, mangaSources).collect { emissions++ }
        }

        preferSources(type, reversed = true)

        emissions shouldBe 2
    }

    @Test
    fun `a membership change still asks for a reconcile`() = runTest {
        var emissions = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            stitchInputChanges(ContentType.MANGA, repository, preferences, mangaSources).collect { emissions++ }
        }

        memberships.value = mapOf(1L to 10L, 2L to 10L)

        emissions shouldBe 2
    }

    @Test
    fun `installing a source asks for a reconcile`() = runTest {
        var emissions = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            stitchInputChanges(ContentType.MANGA, repository, preferences, mangaSources).collect { emissions++ }
        }

        installed.value = listOf(source(1L), source(2L))

        emissions shouldBe 2
    }

    @ParameterizedTest
    @EnumSource(value = ContentType::class, names = ["MANGA", "NOVELS"])
    fun `a changed language on the same source asks for a reconcile`(type: ContentType) = runTest {
        fun novel(language: String) = mockk<NovelSource> {
            every { id } returns "1"
            every { lang } returns language
        }
        val registered = MutableStateFlow(listOf(novel("en")))
        val changes = when (type) {
            ContentType.MANGA -> mangaSources
            ContentType.NOVELS -> novelStitchSources(mockk<NovelSourceManager> { every { sources } returns registered })
            ContentType.ALL -> error("No shared registry")
        }
        var emissions = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            stitchInputChanges(type, repository, preferences, changes).collect { emissions++ }
        }

        installed.value = listOf(source(1L, "ja"))
        registered.value = listOf(novel("ja"))

        emissions shouldBe 2
    }

    // A delegated source answers the gallery check only while delegation is on, with no id changing.
    @Test
    fun `switching delegated sources asks for a reconcile`() = runTest {
        var emissions = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            stitchInputChanges(ContentType.MANGA, repository, preferences, mangaSources).collect { emissions++ }
        }

        delegate.delegateSources().set(false)

        emissions shouldBe 2
    }
}
