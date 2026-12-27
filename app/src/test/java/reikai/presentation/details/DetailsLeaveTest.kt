package reikai.presentation.details

import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation3.runtime.NavKey
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Serializable
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import reikai.data.novel.tts.NovelTtsSession
import reikai.domain.novel.tts.TtsPlayback
import reikai.navigation.ReaderReturn
import reikai.presentation.ComposeTestHost
import reikai.presentation.OtherTestRoute
import reikai.presentation.TestRootRoute
import reikai.presentation.reader.EXTRA_FOLLOW_SESSION
import reikai.presentation.testNavigator

/**
 * A details page left by Back or its arrow, the page being [OtherTestRoute]: one a chapter link opened reopens
 * that chapter, and Back stays with whatever else holds it when the page did not come from a link or is not on top.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class DetailsLeaveTest(private val case: Case) {

    enum class Case(
        val byArrow: Boolean,
        val fromLink: Boolean,
        val sheetOnTop: Boolean,
        val reopens: Boolean,
        val preview: Boolean = false,
        val speaking: Boolean = false,
    ) {
        BackFromLink(byArrow = false, fromLink = true, sheetOnTop = false, reopens = true),
        ArrowFromLink(byArrow = true, fromLink = true, sheetOnTop = false, reopens = true),
        BackFromPreviewLink(byArrow = false, fromLink = true, sheetOnTop = false, reopens = true, preview = true),
        BackWhileSpeaking(byArrow = false, fromLink = true, sheetOnTop = false, reopens = true, speaking = true),
        BackUnderSheet(byArrow = false, fromLink = true, sheetOnTop = true, reopens = false),
        BackNotFromLink(byArrow = false, fromLink = false, sheetOnTop = false, reopens = false),
        ArrowNotFromLink(byArrow = true, fromLink = false, sheetOnTop = false, reopens = false),
    }

    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @After
    fun tearDown() = NovelTtsSession.reset()

    @Test
    fun `leaving the page`() {
        val playback = if (case.speaking) TtsPlayback.Playing else TtsPlayback.Stopped
        NovelTtsSession.publish(NovelTtsSession.State(playback, title = ""))
        val stack = listOfNotNull(TestRootRoute, OtherTestRoute, SheetRoute.takeIf { case.sheetOnTop })
        val navigator = testNavigator(*stack.toTypedArray())
        var backElsewhere = false
        compose.setContent {
            ComposeTestHost(navigator = navigator) {
                // Composed first, so it stands for the app's own Back and only answers what the page leaves.
                BackHandler { backElsewhere = true }
                val back = BACK.copy(preview = case.preview).takeIf { case.fromLink }
                val leave = rememberDetailsLeave(OtherTestRoute, back)
                TextButton(onClick = leave) { Text("Up") }
            }
        }

        if (case.byArrow) {
            compose.onNodeWithText("Up").performClick()
        } else {
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        }
        compose.waitForIdle()

        val started = shadowOf(compose.activity.application).nextStartedActivity
        if (case.reopens) {
            started.component?.className shouldBe ReaderActivity::class.java.name
            started.getLongExtra("chapter", -1L) shouldBe BACK.chapterId
            started.getLongExtra("novel_start_position", -1L) shouldBe BACK.position
            started.getBooleanExtra("novel_search_preview", false) shouldBe case.preview
            // Not following ends read aloud, which carried on while the page was open.
            started.getBooleanExtra(EXTRA_FOLLOW_SESSION, false) shouldBe case.speaking
            navigator.routes shouldBe listOf(TestRootRoute)
        } else {
            started shouldBe null
            backElsewhere shouldBe !case.byArrow
            // The arrow leaves the page all the same; Back left to the app moves nothing here.
            navigator.routes shouldBe if (case.byArrow) listOf(TestRootRoute) else stack
        }
    }

    companion object {
        private val BACK =
            ReaderReturn(novelId = 3L, chapterId = 7L, sourceScoped = false, position = 4_200L, preview = false)

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases() = Case.entries.map { arrayOf<Any>(it) }
    }
}

@Serializable
private data object SheetRoute : NavKey
