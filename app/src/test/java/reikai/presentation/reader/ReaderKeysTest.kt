package reikai.presentation.reader

import android.view.KeyEvent
import eu.kanade.tachiyomi.ui.reader.viewer.ViewerNavigation.Action
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class ReaderKeysTest {

    @ParameterizedTest(name = "{0} ctrl={1} rtl={2} -> {3}")
    @MethodSource("keys")
    fun `a reader key asks for its action on release`(code: Int, ctrl: Boolean, rtl: Boolean, expected: Action) {
        val asked = mutableListOf<Action>()

        val _ =
            handleReaderKey(key(code, KeyEvent.ACTION_UP, if (ctrl) KeyEvent.META_CTRL_ON else 0), rtl, held = false) {
                asked += it
            }

        asked shouldBe listOf(expected)
    }

    @Test
    fun `a key press is taken without acting`() {
        val asked = mutableListOf<Action>()

        val handled =
            handleReaderKey(key(KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.ACTION_DOWN), rtl = false, held = false) {
                asked += it
            }

        (handled to asked) shouldBe (true to emptyList<Action>())
    }

    /** Held while a saved place waits on its pictures, as a touch is, since a move would cancel the landing. */
    @Test
    fun `a key released while the page is held is taken without acting`() {
        val asked = mutableListOf<Action>()

        val handled =
            handleReaderKey(key(KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.ACTION_UP), rtl = false, held = true) {
                asked += it
            }

        (handled to asked) shouldBe (true to emptyList<Action>())
    }

    @Test
    fun `a key the reader has no use for is left to the system`() {
        handleReaderKey(key(KeyEvent.KEYCODE_A, KeyEvent.ACTION_UP), rtl = false, held = false) {} shouldBe false
    }

    @ParameterizedTest(name = "{0} active={1} inverted={2} -> {3}")
    @MethodSource("directions")
    fun `a key reads on or back, a volume key only while active`(
        code: Int,
        volumeActive: Boolean,
        volumeInverted: Boolean,
        expected: Int,
    ) {
        readerKeyDirection(key(code, KeyEvent.ACTION_DOWN), rtl = false, volumeActive, volumeInverted) shouldBe expected
    }

    /** A key let go while the reader lost focus never comes up, so the next press must end the hold. */
    @Test
    fun `a fresh press ends a hold whose release never came`() {
        val held = HeldKeys()
        val releases = mutableListOf<Unit>()
        val _ = held.take(key(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, repeats = 1), 1, {}) {
            releases +=
                Unit
        }

        val taken = held.take(key(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN), 1, {}) { releases += Unit }

        (taken to releases.size) shouldBe (false to 1)
    }

    /** The menu can take the volume keys mid-hold, and the scroll must still stop when the key comes up. */
    @Test
    fun `the held key's release ends the hold whatever it reads by then`() {
        val held = HeldKeys()
        val releases = mutableListOf<Unit>()
        val _ = held.take(key(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_DOWN, repeats = 1), 1, {}) {
            releases +=
                Unit
        }

        val taken = held.take(key(KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.ACTION_UP), 0, {}) { releases += Unit }

        (taken to releases.size) shouldBe (true to 1)
    }

    companion object {
        @JvmStatic
        fun directions() = listOf(
            Arguments.of(KeyEvent.KEYCODE_VOLUME_DOWN, true, false, 1),
            Arguments.of(KeyEvent.KEYCODE_VOLUME_DOWN, true, true, -1),
            Arguments.of(KeyEvent.KEYCODE_VOLUME_UP, true, false, -1),
            Arguments.of(KeyEvent.KEYCODE_VOLUME_DOWN, false, false, 0),
            Arguments.of(KeyEvent.KEYCODE_PAGE_DOWN, false, false, 1),
            Arguments.of(KeyEvent.KEYCODE_DPAD_UP, false, false, -1),
            Arguments.of(KeyEvent.KEYCODE_MENU, false, false, 0),
        )

        @JvmStatic
        fun keys() = listOf(
            Arguments.of(KeyEvent.KEYCODE_DPAD_RIGHT, false, false, Action.FORWARD),
            Arguments.of(KeyEvent.KEYCODE_DPAD_RIGHT, false, true, Action.BACKWARD),
            Arguments.of(KeyEvent.KEYCODE_DPAD_RIGHT, true, true, Action.FORWARD),
            Arguments.of(KeyEvent.KEYCODE_DPAD_LEFT, false, false, Action.BACKWARD),
            Arguments.of(KeyEvent.KEYCODE_DPAD_LEFT, false, true, Action.FORWARD),
            Arguments.of(KeyEvent.KEYCODE_DPAD_LEFT, true, true, Action.BACKWARD),
            Arguments.of(KeyEvent.KEYCODE_DPAD_DOWN, false, true, Action.FORWARD),
            Arguments.of(KeyEvent.KEYCODE_PAGE_DOWN, false, false, Action.FORWARD),
            Arguments.of(KeyEvent.KEYCODE_DPAD_UP, false, true, Action.BACKWARD),
            Arguments.of(KeyEvent.KEYCODE_PAGE_UP, false, false, Action.BACKWARD),
            Arguments.of(KeyEvent.KEYCODE_MENU, false, false, Action.MENU),
        )
    }
}

private fun key(code: Int, keyAction: Int, meta: Int = 0, repeats: Int = 0): KeyEvent = mockk {
    every { keyCode } returns code
    every { action } returns keyAction
    every { metaState } returns meta
    every { repeatCount } returns repeats
}
