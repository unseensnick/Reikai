package reikai.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import mihon.core.migration.Migrator
import net.bytebuddy.agent.ByteBuddyAgent
import net.bytebuddy.agent.builder.AgentBuilder
import net.bytebuddy.asm.Advice
import net.bytebuddy.matcher.ElementMatchers.named
import net.bytebuddy.matcher.ElementMatchers.none

/**
 * What Dispatchers.IO and Default answer while a test swaps them, read by [IoAdvice] and [DefaultAdvice]. One
 * volatile write swaps both, so work another test left running reads the real pair or the test's, never a half
 * made stub. Mockk's static mocking has such a moment, and its `coEvery` leaves Default a bare mock.
 */
object SwappedDispatchers {
    class Pair(val io: CoroutineDispatcher, val default: CoroutineDispatcher?)

    @Volatile
    private var swapped: Pair? = null

    // The getters are instrumented once per class loader, as Robolectric loads its own Dispatchers
    private val instrumented by lazy {
        val advice = Advice.withCustomMapping().with(Advice.AssignReturned.Factory())
        val _ = AgentBuilder.Default()
            .disableClassFormatChanges()
            .with(AgentBuilder.RedefinitionStrategy.RETRANSFORMATION)
            .with(AgentBuilder.RedefinitionStrategy.Listener.ErrorEscalating.FAIL_FAST)
            .ignore(none())
            .type { type, loader, _, _, _ ->
                type.name == Dispatchers::class.java.name && loader === Dispatchers::class.java.classLoader
            }
            .transform { builder, _, _, _, _ ->
                builder
                    .visit(advice.to(IoAdvice::class.java).on(named("getIO")))
                    .visit(advice.to(DefaultAdvice::class.java).on(named("getDefault")))
            }
            .installOn(ByteBuddyAgent.install())
    }

    fun set(pair: Pair?) {
        instrumented
        swapped = pair
    }

    @JvmStatic
    fun io(real: CoroutineDispatcher): CoroutineDispatcher = swapped?.io ?: real

    @JvmStatic
    fun default(real: CoroutineDispatcher): CoroutineDispatcher = swapped?.default ?: real
}

object IoAdvice {
    @JvmStatic
    @Advice.OnMethodExit
    @Advice.AssignReturned.ToReturned
    fun exit(@Advice.Return real: CoroutineDispatcher): CoroutineDispatcher = SwappedDispatchers.io(real)
}

object DefaultAdvice {
    @JvmStatic
    @Advice.OnMethodExit
    @Advice.AssignReturned.ToReturned
    fun exit(@Advice.Return real: CoroutineDispatcher): CoroutineDispatcher = SwappedDispatchers.default(real)
}

/**
 * Answers [dispatcher] for Dispatchers.IO until [resetIoDispatcher]. An object that binds IO on first use would
 * keep it for the rest of the test JVM, so those are first used here on the real one: Migrator's scope is, and a
 * later test's migration otherwise waits on a finished scheduler.
 */
fun mockIoDispatcher(dispatcher: CoroutineDispatcher) {
    check(Migrator.scope.isActive)
    SwappedDispatchers.set(SwappedDispatchers.Pair(io = dispatcher, default = null))
}

fun resetIoDispatcher() = SwappedDispatchers.set(null)

/**
 * Puts Main on [main] and IO and Default on one dispatcher over its scheduler, so `runTest`, which takes
 * Main's scheduler, drives every launch in virtual time. Undone by [resetVirtualDispatchers].
 */
@IgnorableReturnValue
fun virtualDispatchers(main: TestDispatcher = StandardTestDispatcher()): TestDispatcher {
    Dispatchers.setMain(main)
    val background = StandardTestDispatcher(main.scheduler)
    check(Migrator.scope.isActive)
    SwappedDispatchers.set(SwappedDispatchers.Pair(io = background, default = background))
    return background
}

fun resetVirtualDispatchers() {
    resetIoDispatcher()
    Dispatchers.resetMain()
}
