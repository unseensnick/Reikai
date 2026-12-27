package reikai.presentation.reader.settings

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import ca.mpreg.webgpuviewer.renderer.ImageFilterWgsl
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.viewer.webgpu.WebGpuShader
import eu.kanade.tachiyomi.ui.reader.viewer.webgpu.WebGpuShaders
import io.kotest.matchers.shouldBe
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import reikai.presentation.ComposeTestHost
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/** A bool or an enum has no bounds, so it gets a switch or its options by name rather than a number field. */
@RunWith(RobolectricTestRunner::class)
class ShaderParamsTest {

    @get:Rule
    val compose = createComposeRule()

    private val pref = ReaderPreferences(InMemoryPreferenceStore()).imageFilters
    private val shader = WebGpuShader(file = "f.wgsl", name = "Filter")
    private val params = ImageFilterWgsl(SOURCE, "Filter").params

    @Test
    fun `reordering an old list preserves new settings and imports without reviving deleted files`() {
        val updated = shader.copy(values = mapOf("weight" to 1f))
        val other = shader.copy(file = "other.wgsl")
        val imported = shader.copy(file = "new.wgsl")
        pref.set(listOf(updated, other, imported))
        WebGpuShaders.reorder(pref, listOf(other, shader, shader.copy(file = "removed.wgsl")))
        pref.get() shouldBe listOf(other, updated, imported)
    }

    @Test
    fun `restored nonfinite overrides leave the default and valid options usable`() {
        val file = "12345678-abcd-1234-abcd-123456789abc.wgsl"
        val restored = WebGpuShaders.deserialize(
            "$file\tFilter\tedge=NaN;flip=1;other=-Infinity;large=1e100",
        ).single()
        restored.values shouldBe mapOf("flip" to 1f)
        pref.set(listOf(restored))
        compose.setContent { ComposeTestHost { ShaderParams(pref, restored, params) } }
        compose.onNodeWithText("soft").assertIsDisplayed()
    }

    private fun show() {
        pref.set(listOf(shader))
        compose.setContent { ComposeTestHost { ShaderParams(pref, shader, params) } }
    }

    @Test
    fun `a bool parameter is a switch that saves on`() {
        show()

        compose.onNode(isToggleable()).performSemanticsAction(SemanticsActions.OnClick)

        pref.get().single().values["flip"] shouldBe 1f
    }

    /** The switch alone carried no text, so TalkBack read its state with no parameter to name it. */
    @Test
    fun `a bool parameter's switch is named by its parameter`() {
        show()

        compose.onNode(isToggleable() and hasText("flip")).assertExists()
    }

    @Test
    fun `an enum parameter shows its option by name`() {
        show()

        compose.onNodeWithText("soft").assertIsDisplayed()
    }

    @Test
    fun `picking an enum parameter's option saves its index`() {
        show()

        compose.onNodeWithText("soft").performClick()
        compose.onNodeWithText("sharp").performClick()

        pref.get().single().values["edge"] shouldBe 0f
    }

    private companion object {
        val SOURCE = """
            //!DESC filter
            //!HOOK MAIN
            //!BIND HOOKED
            //!COMPUTE 8 8
            //!PARAM flip
            //!TYPE bool
            //!DEFAULT false
            override flip: bool = false;
            //!PARAM edge
            //!TYPE enum
            //!OPTIONS sharp soft
            //!DEFAULT soft
            override edge: u32 = 1u;
            @group(0) @binding(0) var tex: texture_2d<f32>;
            @group(0) @binding(1) var outputTexture: texture_storage_2d<rgba16float, write>;

            @compute @workgroup_size(8, 8)
            fn main(@builtin(global_invocation_id) id: vec3<u32>) {
                textureStore(outputTexture, id.xy, textureLoad(tex, id.xy, 0));
            }
        """.trimIndent()
    }
}
