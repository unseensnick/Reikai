package reikai.util

import android.os.Bundle
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** A rotation while a shared file waited dropped it, and so did Android reopening a screen it had closed. */
@RunWith(RobolectricTestRunner::class)
class LaunchIntentTest {

    private fun LaunchIntent.recreated() = LaunchIntent(Bundle().also(::save))

    private fun acted() = LaunchIntent(null).apply { handled() }

    @Test
    fun `a launch recreated before it was acted on still waits`() {
        LaunchIntent(null).recreated().isWaiting shouldBe true
    }

    @Test
    fun `a launch acted on is not acted on again once recreated`() {
        acted().recreated().isWaiting shouldBe false
    }

    /** As a notification does that reopens the app after Android closed it in the background. */
    @Test
    fun `an intent a restored screen is handed before the library opens waits for it`() {
        acted().recreated().apply { arrived() }.isWaiting shouldBe true
    }

    /** Or a rotation while a shared file is looked at would switch incognito off, as opening the app does. */
    @Test
    fun `an intent that waits over a rotation does not count as opening the app`() {
        val shared = acted().recreated().apply { arrived() }.recreated()

        (shared.isWaiting to shared.isLaunch) shouldBe (true to false)
    }

    @Test
    fun `a launch not yet acted on still counts as opening the app once recreated`() {
        LaunchIntent(null).recreated().isLaunch shouldBe true
    }

    /** They share the activity's one intent, so the second takes the first's place and is acted on once. */
    @Test
    fun `two intents before the library opens wait as one`() {
        val launch = acted().apply {
            arrived()
            arrived()
            handled()
        }

        launch.isWaiting shouldBe false
    }

    @Test
    fun `an intent still being acted on keeps waiting when one before it is done`() {
        val launch = acted().apply {
            isListening = true
            arrived()
            arrived()
            handled()
        }

        launch.recreated().isWaiting shouldBe true
    }
}
