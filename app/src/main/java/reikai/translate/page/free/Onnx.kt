package reikai.translate.page.free

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * A reader's open sessions, which its work runs [inside]: ONNX Runtime frees a closed session's memory at once, so a
 * close waits for work still running, and work after the close fails rather than read freed memory.
 */
internal class OpenSessions(private val sessions: List<AutoCloseable>) : AutoCloseable {
    private val lock = Any()
    private var closed = false

    fun <T> inside(block: () -> T): T = synchronized(lock) {
        check(!closed) { "The page models were closed" }
        block()
    }

    override fun close() = synchronized(lock) {
        closed = true
        sessions.forEach(AutoCloseable::close)
    }
}

/** ONNX Runtime's one environment, its telemetry switched off before any model opens. */
internal object Onnx {

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment().apply { setTelemetry(false) } }

    fun session(model: File): OrtSession = env.createSession(model.path)

    /**
     * [build] handed a way to open sessions and the list of those it opened, which it keeps to close later; if it
     * throws, every session it opened is closed before the error goes on.
     */
    inline fun <T> opening(build: (open: (File) -> OrtSession, opened: List<OrtSession>) -> T): T {
        val opened = mutableListOf<OrtSession>()
        try {
            return build({ session(it).also(opened::add) }, opened)
        } catch (e: Exception) {
            opened.forEach(OrtSession::close)
            throw e
        }
    }

    fun floats(values: FloatArray, vararg shape: Long): OnnxTensor =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(values), shape)

    fun longs(values: LongArray, vararg shape: Long): OnnxTensor =
        OnnxTensor.createTensor(env, LongBuffer.wrap(values), shape)

    /** The run's first output, copied out with its shape, since the result's own buffer closes with it. */
    fun OrtSession.firstOutput(inputs: Map<String, OnnxTensor>): Pair<FloatArray, LongArray> = outputs(inputs, 1)[0]

    /** The run's first [count] outputs, each copied out with its shape. */
    fun OrtSession.outputs(inputs: Map<String, OnnxTensor>, count: Int): List<Pair<FloatArray, LongArray>> =
        run(inputs).use { result ->
            List(count) {
                val tensor = result[it] as OnnxTensor
                val buffer = tensor.floatBuffer
                FloatArray(buffer.remaining()).also(buffer::get) to tensor.info.shape
            }
        }
}
