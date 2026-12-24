package reikai.presentation.novel.details

import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.novel.export.EpubRun
import reikai.novel.export.EpubTextMode
import reikai.translate.Payees

/** The system picker's answer reaching a page rebuilt after the process died still exports the chapters picked before. */
@RunWith(RobolectricTestRunner::class)
class EpubExportPickerRestoreTest {

    @get:Rule
    val compose = createComposeRule()

    private val launched = mutableListOf<Int>()

    // Stands in for the Activity's registry, which outlives the page's composition as it does across process death.
    private val registry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            launched += requestCode
        }
    }
    private val registryOwner = object : ActivityResultRegistryOwner {
        override val activityResultRegistry = registry
    }

    @Test
    fun `an answer reaching a restored page exports the chapters and text picked before, agreed to what was asked`() {
        val restoration = StateRestorationTester(compose)
        val exports = mutableListOf<Export>()
        val opened = mutableListOf<Long>()
        var start: ((Boolean, EpubRun?, EpubTextMode, String, Payees?) -> Unit)? = null
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner) {
                start = rememberEpubExport { target, pictures, run, mode, agreed, since ->
                    exports += Export(target, pictures, run, mode, agreed)
                    opened += since
                }
            }
        }
        val before = System.currentTimeMillis()
        compose.runOnIdle { start!!(true, EpubRun(2, 21L, 30L), EpubTextMode.BOTH, "Series.epub", Payees("Claude")) }

        val after = System.currentTimeMillis()
        restoration.emulateSavedInstanceStateRestore()
        val target = Uri.parse("content://documents/Series.epub")
        compose.runOnIdle { registry.dispatchResult(launched.single(), target) }

        exports shouldBe listOf(Export(target, true, EpubRun(2, 21L, 30L), EpubTextMode.BOTH, Payees("Claude")))
        (opened.single() in before..after) shouldBe true
    }

    private data class Export(
        val target: Uri,
        val includePictures: Boolean,
        val run: EpubRun?,
        val mode: EpubTextMode,
        val agreed: Payees?,
    )
}
