package app.cash.quickjs

import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import reikai.quickjs.createQuickJs
import java.io.Closeable
import java.util.concurrent.Executors
import com.dokar.quickjs.QuickJs as DokarQuickJs

/**
 * Legacy `app.cash.quickjs.QuickJs` contract bridged onto dokar3's engine on a dedicated thread
 * (see `docs/dev/subsystems/ln-plugin-host.md` for full ABI, value-shape, and exception details).
 * Kept from R8 by `-keep class app.cash.quickjs.**`, which also covers [QuickJsException].
 */
@Suppress("unused")
class QuickJs private constructor() : Closeable {

    private val dispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "quickjs-compat").apply { isDaemon = true }
    }.asCoroutineDispatcher()

    // Created lazily on the dedicated thread so all native access stays on one thread.
    private var engine: DokarQuickJs? = null

    private fun <R> onJsThread(block: suspend (DokarQuickJs) -> R): R = runBlocking(dispatcher) {
        val current = engine ?: createQuickJs(dispatcher).also { engine = it }
        block(current)
    }

    /** Evaluate JavaScript and return the result in Cash's shapes: a primitive, or Object[] for an array. */
    fun evaluate(script: String): Any? = asCashException { onJsThread { toCashValue(it.evaluate<Any?>(script)) } }

    /** Cash exposed a file-name overload; the name is only used for stack traces. */
    fun evaluate(script: String, fileName: String): Any? =
        asCashException { onJsThread { toCashValue(it.evaluate<Any?>(script, fileName)) } }

    /**
     * Compile JS to QuickJS bytecode, throwing [QuickJsException] on a syntax error as Cash did.
     * dokar's bytecode runs on any engine in this process (same native version), which is the
     * only portability Cash ever offered either.
     */
    fun compile(sourceCode: String, fileName: String): ByteArray = asCashException {
        onJsThread { it.compile(sourceCode, fileName, false) }
    }

    /** Load and execute QuickJS bytecode compiled by [compile]. */
    fun execute(bytecode: ByteArray): Any? = asCashException {
        onJsThread { toCashValue(it.evaluate<Any?>(bytecode)) }
    }

    /** Interface binding is unused by current extensions; fail loudly rather than silently. */
    fun <T : Any> get(name: String, type: Class<T>): T =
        throw UnsupportedOperationException("app.cash.quickjs.QuickJs.get is not supported")

    fun <T : Any> set(name: String, type: Class<T>, instance: T): Unit =
        throw UnsupportedOperationException("app.cash.quickjs.QuickJs.set is not supported")

    override fun close() {
        try {
            engine?.let { active -> runBlocking(dispatcher) { active.close() } }
        } finally {
            dispatcher.close()
        }
    }

    companion object {
        @JvmStatic
        fun create(): QuickJs = QuickJs()
    }
}

/**
 * dokar's engine throws its own `com.dokar.quickjs.QuickJsException`; Cash's API threw
 * `app.cash.quickjs.QuickJsException`, and that is the type extensions catch. Translate, with
 * the original kept as the cause. (dokar 1.0.5's exception carries only a message; the stack
 * it prints is already in the message text, and its `QuickJsInterruptedException` does not
 * exist at this version, so nothing else needs mapping.)
 */
internal inline fun <R> asCashException(block: () -> R): R = try {
    block()
} catch (e: com.dokar.quickjs.QuickJsException) {
    throw QuickJsException(e.message).apply { initCause(e) }
}

/**
 * Maps dokar's untyped results to Cash's JNI shapes: int32 `Long` -> `Int`, float64 `Double`
 * unchanged, `List` -> nested `Object[]`, and Map-backed `JsObject`/functions -> `null`.
 * See `docs/dev/subsystems/ln-plugin-host.md` for why QuickJS's int32/float64 tags make this exact.
 */
internal fun toCashValue(value: Any?): Any? = when (value) {
    is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else value.toDouble()
    is List<*> -> Array(value.size) { toCashValue(value[it]) }
    // dokar answers its Map-backed JsObject for JS objects; Cash answered null.
    is Map<*, *> -> null
    else -> value
}
