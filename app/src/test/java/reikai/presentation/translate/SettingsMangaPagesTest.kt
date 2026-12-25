package reikai.presentation.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import eu.kanade.presentation.more.settings.Preference
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.TranslationPreferences
import reikai.novel.font.NovelFont
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.page.model.FolderListing
import reikai.translate.page.model.PageModel
import reikai.translate.page.model.PageModels

/** Turning manga pages on asks before the page models download, and turns on only with the answer. */
@RunWith(RobolectricTestRunner::class)
class SettingsMangaPagesTest {

    @get:Rule
    val compose = createComposeRule()

    private val models = mockk<PageModels>(relaxed = true) {
        every { missingBytes() } returns 390_000_000L
        every { checkMissingBytes() } returns 133_000_000L
        every { onDisk } returns flowOf(PageModels.OnDisk(FolderListing(emptyMap())))
    }

    private class Graphed(base: Context, models: PageModels) :
        ContextWrapper(base),
        GraphProvider<AppGraph> {
        override val graph: AppGraph = mockk(relaxed = true) {
            every { pageModels } returns models
            every { novelFontManager } returns mockk {
                coEvery { installed() } returns listOf(NovelFont("Mine.ttf", "Mine"))
            }
        }

        override fun getApplicationContext(): Context = this
    }

    @Test
    fun `switching manga pages on with the models missing asks first, and Download turns it on`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore())
        var item: Preference.PreferenceItem.SwitchPreference? = null
        var turnOn: () -> Unit = {}
        var answered: Boolean? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides Graphed(ApplicationProvider.getApplicationContext(), models),
            ) {
                ComposeTestHost {
                    item = SettingsTranslationScreen.mangaPagesItem(preferences, visible = true)
                        as Preference.PreferenceItem.SwitchPreference
                    val scope = rememberCoroutineScope()
                    turnOn = { scope.launch { answered = item!!.onValueChanged(true) } }
                }
            }
        }

        turnOn()
        // The switch's own answer: false keeps it off until the dialog's
        compose.waitUntil { answered != null }
        compose.onNodeWithText("About 390 MB, to read and letter pages on this device").assertExists()
        compose.onNodeWithText("Download").performClick()
        compose.waitForIdle()

        (answered to preferences.translateMangaPages().get()) shouldBe (false to true)
        verify { models.download() }
    }

    // Its pages are drawn in the app's own font, so the row names that one
    @Test
    fun `a font row names the font chosen, and the app's own once that font is gone`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore())
        var shown = emptyList<String?>()
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides Graphed(ApplicationProvider.getApplicationContext(), models),
            ) {
                ComposeTestHost {
                    @Suppress("UNCHECKED_CAST")
                    val rows = SettingsTranslationScreen.fontItems(preferences)
                        as List<Preference.PreferenceItem.ListPreference<String>>
                    shown = listOf(rows.first(), rows.last()).flatMap { row ->
                        listOf("Mine.ttf", "Gone.ttf", "").map { row.subtitleProvider(it, row.entries) }
                    }
                }
            }
        }

        compose.waitUntil { "Mine" in shown }
        shown shouldBe
            listOf("Mine", "Comic Neue", "Comic Neue", "Mine", "Kaushan Script", "Kaushan Script")
    }

    @Test
    fun `Check page readings on a page reader that charges says each reread is a paid request`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore())
        var item: Preference.PreferenceItem.SwitchPreference? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides Graphed(ApplicationProvider.getApplicationContext(), models),
            ) {
                ComposeTestHost {
                    item = SettingsTranslationScreen.checkReadingsItem(
                        preferences,
                        reading = mockk<TranslationEngine>(moreInterfaces = arrayOf(ReadsImages::class)) {
                            every { chargesPerUse } returns true
                        },
                        visible = true,
                    ) as Preference.PreferenceItem.SwitchPreference
                }
            }
        }
        compose.waitForIdle()

        item!!.subtitle shouldBe
            "Checks each bubble on this device, each one read again a paid request"
    }

    @Test
    fun `Check page readings left on without its models says pages go unchecked`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { pageCheckReadings().set(true) }
        var item: Preference.PreferenceItem.SwitchPreference? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides Graphed(ApplicationProvider.getApplicationContext(), models),
            ) {
                ComposeTestHost {
                    item = SettingsTranslationScreen.checkReadingsItem(preferences, reading = null, visible = true)
                        as Preference.PreferenceItem.SwitchPreference
                }
            }
        }

        compose.waitUntil { item?.subtitle?.startsWith("Its models") == true }
        item!!.subtitle shouldBe
            "Its models aren't on this device, so pages go unchecked. Turn it off and on to download them"
    }

    @Test
    fun `Check page readings stops saying its models are missing once a download lands them`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore()).apply { pageCheckReadings().set(true) }
        val onDisk = MutableStateFlow(PageModels.OnDisk(FolderListing(emptyMap())))
        every { models.onDisk } returns onDisk
        var item: Preference.PreferenceItem.SwitchPreference? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides Graphed(ApplicationProvider.getApplicationContext(), models),
            ) {
                ComposeTestHost {
                    item = SettingsTranslationScreen.checkReadingsItem(preferences, reading = null, visible = true)
                        as Preference.PreferenceItem.SwitchPreference
                }
            }
        }
        compose.waitUntil { item?.subtitle?.startsWith("Its models") == true }

        onDisk.value = PageModels.OnDisk(FolderListing(PageModel.entries.associate { it.fileName to it.bytes }))

        compose.waitUntil { item?.subtitle?.startsWith("Its models") == false }
    }

    @Test
    fun `switching Check page readings on with its models missing asks first, and Download turns it on`() {
        val preferences = TranslationPreferences(EmittingPreferenceStore())
        var item: Preference.PreferenceItem.SwitchPreference? = null
        var turnOn: () -> Unit = {}
        var answered: Boolean? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides Graphed(ApplicationProvider.getApplicationContext(), models),
            ) {
                ComposeTestHost {
                    item = SettingsTranslationScreen.checkReadingsItem(preferences, reading = null, visible = true)
                        as Preference.PreferenceItem.SwitchPreference
                    val scope = rememberCoroutineScope()
                    turnOn = { scope.launch { answered = item!!.onValueChanged(true) } }
                }
            }
        }

        turnOn()
        compose.waitUntil { answered != null }
        compose.onNodeWithText("About 133 MB, to read speech bubbles again on this device").assertExists()
        compose.onNodeWithText("Download").performClick()
        compose.waitForIdle()

        (answered to preferences.pageCheckReadings().get()) shouldBe (false to true)
        verify { models.downloadChanged() }
    }
}
