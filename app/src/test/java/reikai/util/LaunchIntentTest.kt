package reikai.util

import android.content.Intent
import android.os.Bundle
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A rotation while the library was still opening dropped the file shared to the app, with nothing said. */
@RunWith(RobolectricTestRunner::class)
class LaunchIntentTest {

    private val share = Intent(Intent.ACTION_SEND)
    private val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    private fun LaunchIntent.recreated() = LaunchIntent(Bundle().also(::save))

    @Test
    fun `a launch recreated before it was acted on still waits`() {
        LaunchIntent(null).recreated().isHandled shouldBe false
    }

    @Test
    fun `a launch acted on is not acted on again once recreated`() {
        LaunchIntent(null).apply { handled() }.recreated().isHandled shouldBe true
    }

    @Test
    fun `a share takes the place of the launch waiting, opening the app again does not`() {
        val waiting = LaunchIntent(null)

        listOf(share, launcher).map(waiting::yieldsTo) shouldBe listOf(true, false)
    }

    @Test
    fun `a new intent is left to the open library`() {
        LaunchIntent(null).apply { handled() }.yieldsTo(share) shouldBe false
    }
}
