@file:OptIn(EngineTransport::class)

package reikai.presentation.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.LocalSettingsIndexing
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner
import reikai.domain.library.ContentType
import reikai.domain.library.StoredType
import reikai.domain.task.TaskBannerPreferences
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.ComposeTestHost
import reikai.presentation.components.LocalShownContent
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.FakeSpellings
import reikai.translate.QueueEntry
import reikai.translate.QueueSubject
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationQueue
import reikai.translate.engine.BoxStyle
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationEngines
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.util.mockIoDispatcher

/** The queue, its pace and its parallel chapters are the whole queue's, so they show whatever Show leaves out. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class SettingsTranslationKernelRowsTest(
    private val shown: ContentType,
    private val offlineReader: Boolean,
    private val pacing: List<String>,
) {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `the queue's own rows show for either content type, its pace only beside a page reader on a server`() {
        // The text engine is on the phone
        val rows = translationRows(compose, shown, mapOf(EngineRole.IMAGE_READER to engine(offlineReader)))

        rows.keys shouldContainAll listOf("Translation queue", "Chapters translated at once")
        rows.keys.filter { it in PACING } shouldBe pacing
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "Show {0}, page reader on the phone {1}")
        fun cases() = listOf(
            arrayOf(ContentType.MANGA, false, PACING),
            arrayOf(ContentType.NOVELS, false, PACING),
            arrayOf(ContentType.MANGA, true, emptyList<String>()),
        )

        private val PACING = listOf("Delay between requests", "Wait for an answer")
    }
}

/** Settings search composes the screen to index it, which must build no engine and touch no queue. */
@RunWith(RobolectricTestRunner::class)
class SettingsTranslationIndexingTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `indexing the screen for search restores no queue, which would start translating`() {
        val queue = mockk<TranslationQueue>(relaxed = true) {
            every { queued } returns MutableStateFlow(emptyList())
            every { failed } returns MutableStateFlow(emptyList())
            every { paused } returns MutableStateFlow(false)
        }

        val rows = translationRows(compose, ContentType.NOVELS, emptyMap(), indexing = true, queue = queue)

        rows.keys shouldContainAll listOf("Translation queue")
        coVerify(exactly = 0) { queue.restore() }
    }
}

/** With translation off the screen is its switch, and opening it starts nothing. */
@RunWith(RobolectricTestRunner::class)
class SettingsTranslationOffTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `opening the screen with translation off restores no queue`() {
        val queue = mockk<TranslationQueue>(relaxed = true)

        val rows = translationRows(compose, ContentType.NOVELS, emptyMap(), isOn = false, queue = queue)

        rows.keys shouldBe setOf("Use translation", "About translation")
        coVerify(exactly = 0) { queue.restore() }
    }
}

/** The queue row says what the queue screen holds, failed chapters included. */
@RunWith(RobolectricTestRunner::class)
class SettingsTranslationQueueSummaryTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a queue holding only chapters that failed says so rather than nothing waiting`() {
        val queue = mockk<TranslationQueue>(relaxed = true) {
            every { queued } returns MutableStateFlow(emptyList())
            every { paused } returns MutableStateFlow(false)
            every { failed } returns MutableStateFlow(listOf(QueueEntry(1, 1, 10, 10)))
        }

        val rows = translationRows(compose, ContentType.NOVELS, emptyMap(), queue = queue)

        rows["Translation queue"] shouldBe "1 chapter could not be translated"
    }
}

/** Translate titles asks the picked engine alone, so a backup that charges leaves it on. */
@RunWith(RobolectricTestRunner::class)
class SettingsTranslationChargeNotesTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `a backup engine that charges turns off downloaded chapters, never titles`() {
        val rows = translationRows(
            compose,
            ContentType.ALL,
            mapOf(EngineRole.BACKUP to engine(offline = false, charges = true)),
        )

        (rows["Translate titles"] to rows["Translate downloaded chapters"]) shouldBe
            ("Titles in browse, in your language" to "Off while the engine charges per use")
    }
}

private const val TEXT_ID = 50L

/** An engine that translates nothing, for the settings to read where it runs and whether it charges; any reads pages. */
private fun engine(offline: Boolean, charges: Boolean = false, id: Long = TEXT_ID): TranslationEngine =
    object : TranslationEngine, ReadsImages {
        override val boxes = BoxStyle.PIXELS
        override suspend fun askAboutImage(jpeg: ByteArray, prompt: String) = ""
        override val id = id
        override val name = "Engine $id"
        override val requiresApiKey = charges
        override val isOffline = offline
        override val tags = TagHandling.AS_WRITTEN
        override suspend fun translate(request: TranslationRequest) = TranslationResult.Success(request.texts)
    }

/**
 * Settings > Translation's visible rows, title to subtitle, with Show at [shown], an on-device text engine and
 * [others] in the roles they fill.
 */
private fun translationRows(
    compose: ComposeContentTestRule,
    shown: ContentType,
    others: Map<EngineRole, TranslationEngine>,
    indexing: Boolean = false,
    isOn: Boolean = true,
    queue: TranslationQueue = mockk(relaxed = true) {
        every { queued } returns MutableStateFlow(emptyList())
        every { failed } returns MutableStateFlow(emptyList())
        every { paused } returns MutableStateFlow(false)
    },
): Map<String, String?> {
    // The setup the rows read arrives on IO, which waitForIdle does not wait for, so it runs in place here
    mockIoDispatcher(UnconfinedTestDispatcher())
    try {
        return composedRows(compose, shown, others, indexing, isOn, queue)
    } finally {
        unmockkStatic(Dispatchers::class)
    }
}

private fun composedRows(
    compose: ComposeContentTestRule,
    shown: ContentType,
    others: Map<EngineRole, TranslationEngine>,
    indexing: Boolean,
    isOn: Boolean,
    queue: TranslationQueue,
): Map<String, String?> {
    val store = EmittingPreferenceStore()
    val preferences = TranslationPreferences(store).apply {
        enabled().set(isOn)
        engineId().set(TEXT_ID)
        if (EngineRole.IMAGE_READER in others) pageReader().set(TranslationPreferences.PAGE_READER_AI)
    }
    val text = engine(offline = true)
    val roles = others + (EngineRole.TEXT to text)
    val engines = mockk<TranslationEngines>(relaxed = true) {
        coEvery { offered() } returns listOf(text)
        every { pageReaders } returns emptyMap()
        every { selected() } returns text
        every { backup() } returns roles[EngineRole.BACKUP]
        every { imageReader() } returns roles[EngineRole.IMAGE_READER]
    }
    val planning =
        TranslationPlanning(preferences, engines, FakeGlossaryRepository(), mockk(relaxed = true), FakeSpellings())
    // Each type's queue reads with the roles its own subject names
    val subjects = listOf(
        mockk<QueueSubject> {
            every { type } returns StoredType.NOVELS
            every { this@mockk.roles } returns EngineRole.TEXT_WITH_BACKUP
        },
        mockk<QueueSubject> {
            every { type } returns StoredType.MANGA
            every { this@mockk.roles } returns EngineRole.entries.toSet()
        },
    )
    val graph = mockk<AppGraph>(relaxed = true) {
        every { translationPreferences } returns preferences
        every { translationEngines } returns engines
        every { translationPlanning } returns planning
        every { translationQueue } returns queue
        every { taskBannerPreferences } returns TaskBannerPreferences(store)
        every { novelFontManager } returns mockk(relaxed = true) { coEvery { installed() } returns emptyList() }
    }
    var rows = emptyMap<String, String?>()
    compose.setContent {
        CompositionLocalProvider(
            LocalContext provides RowsGraphed(ApplicationProvider.getApplicationContext(), graph),
            LocalShownContent provides shown,
            LocalSettingsIndexing provides indexing,
        ) {
            ComposeTestHost(
                viewModels = mapOf(
                    SettingsTranslationModel::class to {
                        SettingsTranslationModel(planning, engines, subjects, queue)
                    },
                ),
            ) {
                TranslationRows { rows = it }
            }
        }
    }
    compose.waitForIdle()
    return rows
}

@Composable
private fun TranslationRows(read: (Map<String, String?>) -> Unit) {
    read(
        SettingsTranslationScreen.getPreferences()
            .flatMap {
                when {
                    it !is Preference.PreferenceGroup -> listOf(it)
                    it.visible -> it.preferenceItems
                    else -> emptyList()
                }
            }
            .filterIsInstance<Preference.PreferenceItem<*, *>>()
            .filter { it.visible }
            .associate { it.title to it.subtitle },
    )
}

private class RowsGraphed(base: Context, override val graph: AppGraph) :
    ContextWrapper(base),
    GraphProvider<AppGraph> {
    override fun getApplicationContext(): Context = this
}
