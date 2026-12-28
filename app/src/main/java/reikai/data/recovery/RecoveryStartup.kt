package reikai.data.recovery

import android.app.Activity
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import reikai.presentation.recovery.RecoveryActivity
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
        activity.startActivity(
            Intent(activity, RecoveryActivity::class.java)
                .putExtra(STARTUP, true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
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
