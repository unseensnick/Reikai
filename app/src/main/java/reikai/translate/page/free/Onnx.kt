package reikai.translate.page.free

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * ONNX Runtime's one environment, its telemetry switched off before any model opens. A session is opened only
 * through [reikai.translate.page.PagePipeline], which closes it.
 */
internal object Onnx {

    private val env: OrtEnvironment by lazy { OrtEnvironment.getEnvironment().apply { setTelemetry(false) } }

    fun session(model: File): OrtSession = env.createSession(model.path)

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
