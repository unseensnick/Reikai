package reikai.data.recovery

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ProgressBar
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import reikai.util.MainActivityTarget
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.lang.withUIContext

/** Every main-process entry point shares the same decision, including a worker that starts the process. */
internal object RecoveryStartup {
    const val STARTUP = "reikai.database.startup"

    sealed interface State {
        data object Preparing : State
        data class Blocked(val issue: RecoveryIssue) : State
        data object Ready : State
    }

    @Volatile
    private lateinit var session: Session
    val state: StateFlow<State> get() = session.state
    val isReady: Boolean get() = ::session.isInitialized && state.value === State.Ready

    fun start(scope: CoroutineScope, check: Boolean, prepare: suspend () -> RecoveryIssue?, onReady: () -> Unit) {
        session = Session(scope, prepare, onReady)
        session.start(check)
    }

    fun retry() = session.retry()

    // WorkManager calls the factory on its worker executor. Never wait on Main, which admits the app.
    fun awaitWorker(): Boolean {
        if (isReady) return true
        if (!::session.isInitialized || Looper.myLooper() === Looper.getMainLooper()) return false
        return runBlocking { session.awaitWorker() }
    }

    private const val LIBRARY = "reikai.startup.library"

    // Keep the Android saved-state registry in its original Activity. Never send a Bundle through
    // an exported launch, or build a reader model before its database and queues are selected.
    fun openWhenReady(activity: ComponentActivity, saved: Bundle?, open: () -> Unit) {
        val registry = activity.savedStateRegistry
        val restored = registry.consumeRestoredStateForKey(LIBRARY)
        // Trust bundles from before generation tagging only against the original database.
        var generation = if (restored == null && saved != null) LIBRARY else restored?.getString(LIBRARY)
        registry.registerSavedStateProvider(LIBRARY) {
            Bundle().apply { putString(LIBRARY, generation) }
        }
        val waiting = !isReady
        if (waiting) {
            val loading = FrameLayout(activity).apply {
                addView(ProgressBar(activity), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
            }
            activity.setContentView(loading)
        }
        activity.lifecycleScope.launch {
            val result = session.awaitSelection()
            if (activity.isFinishing) return@launch
            if (result === State.Ready) {
                val selected = DatabaseRecovery.queueStore(LIBRARY)
                if (session.canResume(generation, selected, waiting)) {
                    generation = selected
                    open()
                    return@launch
                }
            }
            redirect(activity)
            activity.finish()
        }
    }

    // Only an ordinary check can resume the original launch. A recovery can change what a row id means.
    private var pending: Intent? = null

    fun resumeIntent(activity: Activity): Intent {
        val launch = pending
        pending = null
        return launch ?: Intent(activity, MainActivityTarget::class.java)
    }

    fun redirect(activity: Activity) {
        pending = if (state.value === State.Preparing && !session.requiredDecision) {
            runCatchingCancellable { pendingLaunch(activity, activity.javaClass, activity.intent) }.getOrNull()
        } else {
            null
        }
        activity.startActivity(recoveryIntent(activity, pending))
    }

    internal class Session(
        private val scope: CoroutineScope,
        private val prepare: suspend () -> RecoveryIssue?,
        private val onReady: () -> Unit,
    ) {
        var requiredDecision = false
            private set

        val state: StateFlow<State>
            field = MutableStateFlow<State>(State.Preparing)

        fun canResume(generation: String?, selected: String, waiting: Boolean): Boolean =
            (!waiting || !requiredDecision) && (generation == null || generation == selected)

        suspend fun awaitSelection(): State = state.first { it !== State.Preparing }

        suspend fun awaitWorker(): Boolean = withTimeoutOrNull(6_000) {
            awaitSelection() === State.Ready && !requiredDecision
        } == true

        fun start(check: Boolean) {
            if (check) checkDatabase() else open()
        }

        fun retry() {
            val blocked = state.value as? State.Blocked ?: return
            if (state.compareAndSet(blocked, State.Preparing)) checkDatabase()
        }

        private fun checkDatabase() {
            // The application scope runs on IO. Do not hold the main thread while copying a library.
            scope.launch {
                val issue = runCatchingCancellable { prepare() }.getOrElse { RecoveryIssue.Failure }
                withUIContext {
                    if (issue == null) {
                        open()
                    } else {
                        requiredDecision = true
                        pending = null
                        state.value = State.Blocked(issue)
                    }
                }
            }
        }

        private fun open() {
            // Let App initialize the migrator before a worker can observe an uninitialized Migrator.await().
            onReady()
            state.value = State.Ready
        }
    }
}
