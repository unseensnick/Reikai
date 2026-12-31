package exh.md

import exh.md.utils.MdUtil
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

class MdUtilTest {

    private val enabled = listOf(11L, 22L, 33L)

    private fun pick(preferred: String) = MdUtil.preferredOrFirst(enabled, preferred) { it }

    @Test
    @DisplayName("the preferred MangaDex source is picked when it is enabled")
    fun preferredIsPicked() {
        pick("22") shouldBe 22L
    }

    @Test
    @DisplayName("no preference picks the first enabled MangaDex source")
    fun unsetPicksFirst() {
        pick("0") shouldBe 11L
    }

    @Test
    @DisplayName("a preferred source that is not enabled falls back to the first")
    fun disabledPreferenceFallsBack() {
        pick("44") shouldBe 11L
    }
}
