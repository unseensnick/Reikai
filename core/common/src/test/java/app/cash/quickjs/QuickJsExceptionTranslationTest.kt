package app.cash.quickjs

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * Extensions are compiled with `compileOnly` against the Cash API and resolve its classes from the
 * host. Comix's `ApicoreKey` (and keiyoushi's synchrony `Deobfuscator`) wrap `evaluate` in
 * `catch (QuickJsException)` because a site's script throws on a bare engine — neither binding
 * defines timers, so that catch is the mechanism the source survives on. The thrown type must be
 * this FQN or those handlers never match (and, with the class absent from the host entirely, the
 * handler resolution itself dies with `NoClassDefFoundError`, which is how Comix broke).
 */
class QuickJsExceptionTranslationTest {

    @Test
    fun `a dokar evaluation failure reaches an extension as the Cash exception type`() {
        val thrown = shouldThrow<QuickJsException> {
            asCashException { throw com.dokar.quickjs.QuickJsException("ReferenceError: 'setInterval' is not defined") }
        }

        thrown.message shouldBe "ReferenceError: 'setInterval' is not defined"
        thrown.cause?.javaClass shouldBe com.dokar.quickjs.QuickJsException::class.java
    }

    @Test
    fun `a non-JS failure passes through untranslated`() {
        shouldThrow<IllegalStateException> {
            asCashException { throw IllegalStateException("engine closed") }
        }
    }
}
