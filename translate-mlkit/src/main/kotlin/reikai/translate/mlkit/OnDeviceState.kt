package reikai.translate.mlkit

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import logcat.asLog
import logcat.logcat

/**
 * What a store of downloaded models on the device holds (files, languages), read when first asked and again after
 * every change its owner makes through [changing], however that change ends. The owner is the store's only writer,
 * so a screen showing [changes] sees a download that lands anywhere in the process, cancelled or failed ones too.
 */
class OnDeviceState<T : Any>(private val read: suspend () -> T) {

    private val held = MutableStateFlow<T?>(null)

    // Reads are serialised, so one that began before a change cannot publish after the read that change ended with
    private val reading = Mutex()

    /** What the store holds, then each change to it; read first if nothing has yet. */
    val changes: Flow<T> = held.onStart { current() }.filterNotNull()

    /** What the store held when last read, or null before the first read. */
    val value: T? get() = held.value

    suspend fun current(): T = held.value ?: reading.withLock { held.value ?: read().also { held.value = it } }

    /** Takes [first], read outside [current] by a caller that cannot suspend, unless a read already landed. */
    fun seed(first: T) {
        held.compareAndSet(null, first)
    }

    /**
     * Runs [change] on the store, then reads it again, even when [change] failed or was cancelled part way. A read
     * that fails keeps what was held, so it never replaces the change's own result or failure.
     */
    suspend fun <R> changing(change: suspend () -> R): R = try {
        change()
    } finally {
        withContext(NonCancellable) {
            reading.withLock {
                try {
                    held.value = read()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.WARN) { "Could not read the models on the device again: ${e.asLog()}" }
                }
            }
        }
    }
}
