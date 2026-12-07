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
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.launch
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.page.model.PageModels

/** Turning manga pages on asks before the page models download, and turns on only with the answer. */
@RunWith(RobolectricTestRunner::class)
class SettingsMangaPagesTest {

    @get:Rule
    val compose = createComposeRule()

    private val models = mockk<PageModels>(relaxed = true) { every { missingBytes() } returns 390_000_000L }

    private class Graphed(base: Context, models: PageModels) :
        ContextWrapper(base),
        GraphProvider<AppGraph> {
        override val graph: AppGraph = mockk(relaxed = true) { every { pageModels } returns models }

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
        compose.onNodeWithText("Download").performClick()
        compose.waitForIdle()

        (answered to preferences.translateMangaPages().get()) shouldBe (false to true)
        verify { models.download() }
    }
}
