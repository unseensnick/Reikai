package reikai.flow

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/**
 * These signals passed on at once the first time, since a screen waits on it, then once they have been
 * quiet for [quiet], or after [longest] of steady ones, so a library update writing for minutes is still
 * answered as it goes rather than only when it ends.
 */
fun Flow<Unit>.settled(quiet: Duration, longest: Duration): Flow<Unit> = channelFlow {
    val inputs = Channel<Unit>(Channel.CONFLATED)
    launch {
        collect { inputs.send(it) }
        inputs.close()
    }
    if (inputs.receiveCatching().isClosed) return@channelFlow
    send(Unit)
    while (!inputs.receiveCatching().isClosed) {
        var closed = false
        // A signal a timeout cut off is covered by the one sent as the wait ends.
        withTimeoutOrNull(longest) {
            while (true) {
                val next = withTimeoutOrNull(quiet) { inputs.receiveCatching() } ?: return@withTimeoutOrNull
                if (next.isClosed) {
                    closed = true
                    return@withTimeoutOrNull
                }
            }
        }
        send(Unit)
        if (closed) return@channelFlow
    }
}
