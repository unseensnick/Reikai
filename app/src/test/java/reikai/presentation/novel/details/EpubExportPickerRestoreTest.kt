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

/** The system picker's answer reaching a page rebuilt after the process died still exports the range picked before. */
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
    fun `an answer reaching a restored page exports the range picked before`() {
        val restoration = StateRestorationTester(compose)
        val exports = mutableListOf<Export>()
        var start: ((Boolean, Int, Int, String) -> Unit)? = null
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registryOwner) {
                start = rememberEpubExport { target, pictures, from, to -> exports += Export(target, pictures, from, to) }
            }
        }
        compose.runOnIdle { start!!(true, 2, 3, "Series.epub") }

        restoration.emulateSavedInstanceStateRestore()
        val target = Uri.parse("content://documents/Series.epub")
        compose.runOnIdle { registry.dispatchResult(launched.single(), target) }

        exports shouldBe listOf(Export(target, includePictures = true, from = 2, to = 3))
    }

    private data class Export(val target: Uri, val includePictures: Boolean, val from: Int, val to: Int)
}
