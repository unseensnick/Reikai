package reikai.presentation.reader

import android.view.InputDevice
import android.view.MotionEvent
import io.kotest.matchers.shouldBe
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RobolectricTestRunner

/** A real MotionEvent, which Robolectric gives the axis and source these read. */
private fun wheelEvent(scroll: Float, action: Int = MotionEvent.ACTION_SCROLL, source: Int = InputDevice.SOURCE_MOUSE) =
    MotionEvent.obtain(
        0L,
        0L,
        action,
        1,
        arrayOf(MotionEvent.PointerProperties().apply { toolType = MotionEvent.TOOL_TYPE_MOUSE }),
        arrayOf(MotionEvent.PointerCoords().apply { setAxisValue(MotionEvent.AXIS_VSCROLL, scroll) }),
        0,
        0,
        1f,
        1f,
        0,
        0,
        source,
        0,
    )

@RunWith(RobolectricTestRunner::class)
class MouseWheelTest {

    @Test
    fun `scrolling down turns forward`() {
        wheelForward(wheelEvent(-1f)) shouldBe true
    }

    @Test
    fun `scrolling up turns back`() {
        wheelForward(wheelEvent(1f)) shouldBe false
    }

    @Test
    fun `a sideways scroll turns nothing`() {
        wheelForward(wheelEvent(0f)) shouldBe null
    }

    @Test
    fun `any other motion turns nothing`() {
        wheelForward(wheelEvent(-1f, action = MotionEvent.ACTION_HOVER_MOVE)) shouldBe null
    }

    @Test
    fun `a joystick's scroll turns nothing`() {
        wheelForward(wheelEvent(-1f, source = InputDevice.SOURCE_JOYSTICK)) shouldBe null
    }
}

/** A wheel scrolling a novel's column is the reader moving it, which a search preview waits for to save its place. */
@RunWith(ParameterizedRobolectricTestRunner::class)
class NovelWheelScrollsTest(private val case: Case) {

    enum class Case(val scroll: Float, val paged: Boolean, val veiled: Boolean, val scrolls: Boolean) {
        Scrolling(scroll = -1f, paged = false, veiled = false, scrolls = true),
        Paged(scroll = -1f, paged = true, veiled = false, scrolls = false),
        Veiled(scroll = -1f, paged = false, veiled = true, scrolls = false),
        Sideways(scroll = 0f, paged = false, veiled = false, scrolls = false),
    }

    @Test
    fun `a wheel scroll is the reader's`() {
        novelWheelScrolls(wheelEvent(case.scroll), case.paged, case.veiled) shouldBe case.scrolls
    }

    companion object {
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0}")
        fun cases() = Case.entries.map { arrayOf<Any>(it) }
    }
}
