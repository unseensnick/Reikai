package app.cash.quickjs

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Engine-backed parity with the Cash binding extensions were compiled against, on the shims'
 * dedicated engine thread. The conversion logic alone is covered by [CashValueTest]; this runs the
 * real JNI path on every ABI the app ships, since marshalling happens in dokar's native layer.
 */
@RunWith(AndroidJUnit4::class)
class CashApiParityTest {

    @Test
    fun numbersMatchCashShapes() {
        QuickJs.create().use { engine ->
            // QuickJS stores integral values that fit int32 with the int32 tag; Cash's JNI answered
            // Integer for those and Double for the float64 tag, dokar answers Long and Double.
            assertEquals(java.lang.Integer::class.java, engine.evaluate("6 * 7")?.javaClass)
            assertEquals(42, engine.evaluate("6 * 7"))
            assertEquals(java.lang.Integer::class.java, engine.evaluate("1.0")?.javaClass)
            assertEquals(java.lang.Double::class.java, engine.evaluate("1.5")?.javaClass)
            assertEquals(java.lang.Double::class.java, engine.evaluate("2147483648")?.javaClass)
            assertEquals(java.lang.Double::class.java, engine.evaluate("NaN")?.javaClass)
        }
    }

    @Test
    fun stringsBooleansAndNullsMatchCashShapes() {
        QuickJs.create().use { engine ->
            assertEquals("ab", engine.evaluate("'a' + 'b'"))
            assertEquals(java.lang.Boolean::class.java, engine.evaluate("2 > 1")?.javaClass)
            assertNull(engine.evaluate("null"))
            assertNull(engine.evaluate("undefined"))
        }
    }

    @Test
    fun arraysAndObjectsMatchCashShapes() {
        QuickJs.create().use { engine ->
            val array = engine.evaluate("[1, 'a', [2]]")
            assertTrue("expected Object[], got ${array?.javaClass}", array is Array<*>)
            array as Array<*>
            assertEquals(3, array.size)
            assertEquals(1, array[0])
            assertEquals("a", array[1])
            assertTrue(array[2] is Array<*>)

            // Cash answered null for objects and functions; extensions null-check on it.
            assertNull(engine.evaluate("({ kid: 'bqr' })"))
            assertNull(engine.evaluate("(function(){})"))
        }
    }

    @Test
    fun evaluationFailuresSurfaceAsTheCashExceptionType() {
        QuickJs.create().use { engine ->
            // The type extensions' catch clauses reference; a raw dokar exception would never match
            // (and before QuickJsException existed here, resolution died with NoClassDefFoundError).
            val thrown = assertThrows(QuickJsException::class.java) {
                engine.evaluate("setInterval")
            }
            assertTrue(thrown.message.orEmpty().contains("setInterval"))
            assertTrue(thrown.cause is com.dokar.quickjs.QuickJsException)

            assertThrows(QuickJsException::class.java) { engine.evaluate("syntax ((") }
        }
    }

    @Test
    fun compileAndExecuteRoundTripAcrossInstances() {
        val bytecode = QuickJs.create().use { engine ->
            assertThrows(QuickJsException::class.java) { engine.compile("syntax ((", "bad.js") }
            engine.compile("function pick(){ return 41 + 1 }; pick()", "good.js")
        }
        QuickJs.create().use { engine ->
            assertEquals(42, engine.execute(bytecode))
        }
    }
}
