package app.cash.quickjs

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * Cash's JNI produced `Integer` for the int32 tag, `Double` for the float64 tag, nested `Object[]`
 * for arrays and `null` for objects; dokar answers `Long`, `Double`, `List` and a Map-backed
 * `JsObject`. Extensions cast (`as Int`) and null-check (`?: fallback`) against Cash's shapes, so
 * the shim has to convert value-for-value (see `toCashValue` in QuickJs.kt for why the number
 * mapping is exact rather than approximate).
 */
class CashValueTest {

    @Test
    fun `a nested JS array reaches an extension as nested Object arrays`() {
        val converted = toCashValue(listOf(listOf("a"), "b")) as Array<*>

        (converted[0] as Array<*>).toList() shouldBe listOf("a")
    }

    @Test
    fun `an int32 number reaches an extension as Integer, not Long`() {
        val converted = toCashValue(42L)

        converted shouldBe 42
        converted?.javaClass shouldBe java.lang.Integer::class.java
    }

    @Test
    fun `a float64 number reaches an extension as Double`() {
        val converted = toCashValue(1.5)

        converted shouldBe 1.5
        converted?.javaClass shouldBe java.lang.Double::class.java
    }

    @Test
    fun `a number beyond int range reaches an extension as Double, never a wrapping Int`() {
        val converted = toCashValue(2147483648L)

        converted shouldBe 2.147483648E9
        converted?.javaClass shouldBe java.lang.Double::class.java
    }

    @Test
    fun `numbers nested in arrays are converted too`() {
        val converted = toCashValue(listOf(1L, 2L)) as Array<*>

        converted.toList() shouldBe listOf(1, 2)
    }

    @Test
    fun `an object or function reaches an extension as null, as Cash answered`() {
        toCashValue(emptyMap<String, Any>()) shouldBe null
        toCashValue(linkedMapOf("kid" to "bqr")) shouldBe null
    }
}
