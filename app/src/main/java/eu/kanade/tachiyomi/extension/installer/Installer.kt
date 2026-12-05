package eu.kanade.tachiyomi.extension.installer

import android.app.Service
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.CallSuper
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.InstallStep
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.util.system.logcat
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Base implementation class for extension installer. To be used inside a foreground [Service].
 */
@OptIn(ExperimentalAtomicApi::class)
abstract class Installer(private val service: Service) {

    private val extensionManager: ExtensionManager by lazy { service.appGraph.extensionManager }

    private var waitingInstall = AtomicReference<Entry?>(null)

    // Guarded by itself: cancellation comes from any thread, not only main
    // RK: a set (not a list) so an extension can't get queued twice (from Komikku 94eac94ce7).
    private val queue = Collections.synchronizedSet(mutableSetOf<Entry>())

    // RK: on the main looper rather than a View's queue, which only drains while attached.
    private val stallHandler = Handler(Looper.getMainLooper())

    private val giveUp = Runnable {
        logcat(LogPriority.WARN) { "Install stalled with no answer; stopping the queue" }
        service.stopSelf()
    }

    private val cancelListener: (Long) -> Unit = { downloadId -> cancelQueue(downloadId) }

    /**
     * Installer readiness. If false, queue check will not run.
     *
     * @see checkQueue
     */
    abstract var ready: Boolean

    /**
     * Add an item to install queue.
     *
     * @param downloadId Download ID as known by [ExtensionManager]
     * @param uri Uri of APK to install
     */
    fun addToQueue(downloadId: Long, uri: Uri) {
        // RK --> the service starts asynchronously, so a cancel can land before this; it is honoured here.
        //     Under the queue's lock, which cancelQueue's lookup takes too, so the cancel sees one or the other.
        synchronized(queue) {
            if (!cancelledIds.remove(downloadId)) queue.add(Entry(downloadId, uri))
        }
        // RK <--
        checkQueue()
    }

    /**
     * Proceeds to install the APK of this entry inside this method. Call [continueQueue]
     * when the install process for this entry is finished to continue the queue.
     *
     * @param entry The [Entry] of item to process
     * @see continueQueue
     */
    @CallSuper
    open fun processEntry(entry: Entry) {
        extensionManager.setInstalling(entry.downloadId)
    }

    /**
     * Called before queue continues. Override this to handle when the removed entry is
     * currently being processed.
     *
     * @return true if this entry can be removed from queue.
     */
    open fun cancelEntry(entry: Entry): Boolean {
        return true
    }

    /**
     * Tells the queue to continue processing the next entry and updates the install step
     * of the completed entry ([waitingInstall]) to [ExtensionManager].
     *
     * @param resultStep new install step for the processed entry.
     * @see waitingInstall
     */
    fun continueQueue(resultStep: InstallStep) {
        val completedEntry = waitingInstall.exchange(null)
        if (completedEntry != null) {
            stallHandler.removeCallbacks(giveUp) // RK: answered, so the stall timer stops
            extensionManager.updateInstallStep(completedEntry.downloadId, resultStep)
            checkQueue()
        }
    }

    /**
     * Checks the queue. The provided service will be stopped if the queue is empty.
     * Will not be run when not ready.
     *
     * @see ready
     */
    fun checkQueue() {
        if (!ready) {
            return
        }
        val nextEntry = synchronized(queue) {
            if (queue.isEmpty()) {
                service.stopSelf()
                return
            }
            val first = queue.first()
            if (!waitingInstall.compareAndSet(null, first)) return
            queue.remove(first) // RK: remove by entry, not index (queue is now a set)
            first
        }
        // RK: an entry that hands off to the system's confirm dialog only finishes when that
        //     dialog answers. Left unanswered nothing ever calls continueQueue, so the service
        //     holds its foreground slot until Android takes the process down. Give up first.
        stallHandler.removeCallbacks(giveUp)
        stallHandler.postDelayed(giveUp, STALLED_INSTALL_TIMEOUT_MS)
        processEntry(nextEntry)
    }

    /**
     * Call this method when the provided service is destroyed.
     */
    @CallSuper
    open fun onDestroy() {
        cancelListeners -= cancelListener
        stallHandler.removeCallbacks(giveUp) // RK: the stall timer goes with the service
        // RK: the one being installed counts too. Without this a give-up leaves its row reading
        //     "installing" with nothing left to finish it, until the app is restarted.
        waitingInstall.exchange(null)?.let {
            extensionManager.updateInstallStep(
                it.downloadId,
                InstallStep.Error("The installer stopped before this one finished"),
            )
        }
        val remaining = synchronized(queue) { queue.toList().also { queue.clear() } }
        remaining.forEach {
            extensionManager.updateInstallStep(
                it.downloadId,
                InstallStep.Error("The installer stopped before it got to this one"),
            )
        }
    }

    protected fun getActiveEntry(): Entry? = waitingInstall.load()

    /**
     * Cancels queue for the provided download ID if exists.
     *
     * @param downloadId Download ID as known by [ExtensionManager]
     */
    private fun cancelQueue(downloadId: Long) {
        val waitingInstall = this.waitingInstall.load()
        // RK: only cancel the in-progress install when ITS id matches; otherwise a cancel could kill
        // an unrelated waiting install (from Komikku 94eac94ce7).
        val toCancel = synchronized(queue) { queue.find { it.downloadId == downloadId } }
            ?: waitingInstall?.takeIf { it.downloadId == downloadId }
            ?: return
        if (cancelEntry(toCancel)) {
            queue.remove(toCancel)
            if (waitingInstall == toCancel) {
                // Currently processing removed entry, continue queue
                this.waitingInstall.store(null)
                checkQueue()
            }
            extensionManager.updateInstallStep(downloadId, InstallStep.Idle)
        }
    }

    /**
     * Install item to queue.
     *
     * @param downloadId Download ID as known by [ExtensionManager]
     * @param uri Uri of APK to install
     */
    data class Entry(val downloadId: Long, val uri: Uri)

    init {
        cancelListeners += cancelListener
    }

    companion object {
        private val cancelListeners = CopyOnWriteArraySet<(Long) -> Unit>()

        // RK: the stall timeout checkQueue arms

        /**
         * How long an install may sit unanswered before the queue is given up. Long enough that
         * someone who walks away mid-confirm still lands their tap, short enough that a stall does
         * not spend the day's foreground allowance, which the library and download jobs draw on too.
         */
        private const val STALLED_INSTALL_TIMEOUT_MS = 30L * 60 * 1000

        /**
         * Attempts to cancel the installation entry for the provided download ID.
         *
         * Runs on the calling thread, so the cancellation is done by the time this returns.
         *
         * @param downloadId Download ID as known by [ExtensionManager]
         */
        fun cancelInstallQueue(downloadId: Long) {
            cancelledIds += downloadId // RK: before the listeners, for an install no installer has queued yet
            cancelListeners.forEach { it(downloadId) }
        }

        // RK -->

        /** Every cancel, kept until its install is next handed over: one can land before the service queues
         *  the entry, which [addToQueue] then drops. */
        private val cancelledIds: MutableSet<Long> = ConcurrentHashMap.newKeySet()

        /** Called as an install is handed to an installer, so a cancel of an earlier attempt does not drop it. */
        fun clearCancel(downloadId: Long) {
            cancelledIds -= downloadId
        }

        /** Takes the cancel of an install whose screen is only now opening; true if there was one. */
        fun takeCancel(downloadId: Long): Boolean = cancelledIds.remove(downloadId)

        // RK <--
    }
}
