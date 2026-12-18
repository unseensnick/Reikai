package reikai.translate

import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a chapter's parts are read again from (a page loader), closed once its owner and every part job holding it let
 * go: a part job shared between runs outlives the run that made its parts, and a closed archive read again crashes.
 */
class SourceHold(private val close: () -> Unit) {
    private val holders = AtomicInteger()

    /** Holds the source until the returned release is called; calling it again does nothing. */
    fun take(): () -> Unit {
        holders.incrementAndGet()
        val released = AtomicBoolean()
        return { if (released.compareAndSet(false, true) && holders.decrementAndGet() == 0) closed() }
    }

    // The last release can come from a part job's completion handler, where a throw would crash the app's scope
    private fun closed() {
        try {
            close()
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Could not close a translation's page source" }
        }
    }
}
