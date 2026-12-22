package reikai.presentation.translate

import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import mihon.app.di.AppGraph
import mihon.core.metro.GraphProvider
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.ComposeTestHost
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.engine.MlKitEngine
import reikai.translate.mlkit.MlKitTranslator
import reikai.translate.mlkit.OnDeviceState
import reikai.translate.page.model.PageModel
import reikai.translate.page.model.PageModels

/** The rows that show which models are on the device follow a download that lands while the screen is open. */
@RunWith(RobolectricTestRunner::class)
class SettingsModelRowsTest {

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private val preferences = TranslationPreferences(EmittingPreferenceStore())

    @Test
    fun `the page models row shows the models a download lands while the screen is open`() {
        val context = mockk<Context> { every { noBackupFilesDir } returns folder.root }
        lateinit var models: PageModels
        // Stands in for the files arriving: each request lands them, then finds nothing
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            PageModel.entries.forEach { model ->
                models.fileOf(model).apply { parentFile?.mkdirs() }.let {
                    java.io.RandomAccessFile(it, "rw").use { f -> f.setLength(model.bytes) }
                }
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                .body("".toResponseBody()).build()
        }.build()
        models =
            PageModels(context, { mockk<NetworkHelper> { every { this@mockk.client } returns client } }, preferences)
        var item: Preference.PreferenceItem.TextPreference? = null
        var download: () -> Unit = {}
        compose.setContent {
            Hosted(graph(pageModels = models)) {
                item = SettingsTranslationScreen.pageModelsItem(visible = true)
                    as Preference.PreferenceItem.TextPreference
                val scope = rememberCoroutineScope()
                download = { scope.launch(Dispatchers.IO) { val _ = models.fetch(PageReaderSetup.Phone) { _, _ -> } } }
            }
        }
        compose.waitForIdle()
        val hiddenFirst = item?.visible == false

        download()

        compose.waitUntil(WAIT) { item?.visible == true }
        hiddenFirst shouldBe true
    }

    @Test
    fun `the language models row counts a model the background queue fetches while the screen is open`() {
        var onDevice = setOf("en")
        // ML Kit's store, behind the state the translator keeps of it, as its download goes through
        val state = OnDeviceState { onDevice }
        val translator = mockk<MlKitTranslator> {
            every { included } returns true
            every { supports(any()) } returns true
            every { downloadedModels } returns state.changes
            coEvery { isDownloaded(any()) } answers { firstArg<String>() in onDevice }
            coEvery { download(any(), any()) } coAnswers {
                val language = firstArg<String>()
                state.changing { onDevice = onDevice + language }
            }
        }
        val engine = MlKitEngine(translator, preferences, CoroutineScope(Dispatchers.IO))
        var item: Preference.PreferenceItem.TextPreference? = null
        var translate: () -> Unit = {}
        compose.setContent {
            Hosted(graph(mlKit = translator)) {
                item = SettingsTranslationScreen.modelsItem() as Preference.PreferenceItem.TextPreference
                val scope = rememberCoroutineScope()
                translate = { scope.launch { val _ = engine.readiness("ko", "en") } }
            }
        }
        compose.waitUntil(WAIT) { item?.subtitle == "1 language on this device" }

        translate()

        compose.waitUntil(WAIT) { item?.subtitle == "2 languages on this device" }
    }

    @androidx.compose.runtime.Composable
    private fun Hosted(graph: AppGraph, content: @androidx.compose.runtime.Composable () -> Unit) {
        CompositionLocalProvider(LocalContext provides Graphed(ApplicationProvider.getApplicationContext(), graph)) {
            ComposeTestHost { content() }
        }
    }

    private fun graph(pageModels: PageModels? = null, mlKit: MlKitTranslator? = null): AppGraph = mockk(
        relaxed = true,
    ) {
        pageModels?.let { every { this@mockk.pageModels } returns it }
        mlKit?.let { every { mlKitTranslator } returns it }
    }

    private class Graphed(base: Context, override val graph: AppGraph) :
        ContextWrapper(base),
        GraphProvider<AppGraph> {
        override fun getApplicationContext(): Context = this
    }

    private companion object {
        const val WAIT = 5_000L
    }
}
