package reikai.data.recovery

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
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
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.i18n.MR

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
        session = Session(scope, prepare, onReady = onReady)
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
            activity.setContentView(loading(activity))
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

    // The upgrade can copy a whole library. Compose's own screen needs settings no one can read yet.
    private fun loading(activity: Activity) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        val space = (32 * resources.displayMetrics.density).toInt()
        setPadding(space, space, space, space)
        addView(ProgressBar(activity), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        for ((text, size) in listOf(MR.strings.app_migrating_title to 22f, MR.strings.app_migrating_summary to 14f)) {
            val label = TextView(activity).apply {
                this.text = activity.stringResource(text)
                textSize = size
                gravity = Gravity.CENTER
                setPadding(0, space / 2, 0, 0)
            }
            addView(label, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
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
            runCatching { pendingLaunch(activity, activity.javaClass, activity.intent) }.getOrNull()
        } else {
            null
        }
        activity.startActivity(recoveryIntent(activity, pending))
    }

    internal class Session(
        private val scope: CoroutineScope,
        private val prepare: suspend () -> RecoveryIssue?,
        private val crash: (Throwable) -> Unit = { Handler(Looper.getMainLooper()).post { throw it } },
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
                        // The scope only logs a failure, which would leave the loading screen up for good
                        runCatchingCancellable { open() }.onFailure(crash)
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
