package reikai.translate.mlkit

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Generation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** Gemini Nano on the device, through ML Kit's GenAI Prompt API on AICore; only on the phones Google lists. */
class GeminiNano {

    val included = MlKitBuild.INCLUDED

    private val model by lazy { Generation.getClient() }

    /** Whether the model can answer now, can be fetched, is being fetched, or this phone has none. */
    suspend fun status(): NanoStatus = when (model.checkStatus()) {
        FeatureStatus.AVAILABLE -> NanoStatus.AVAILABLE
        FeatureStatus.DOWNLOADABLE -> NanoStatus.DOWNLOADABLE
        FeatureStatus.DOWNLOADING -> NanoStatus.DOWNLOADING
        else -> NanoStatus.UNAVAILABLE
    }

    /** Fetches the model; true once it is there. */
    suspend fun download(): Boolean = model.download()
        .first { it is DownloadStatus.DownloadCompleted || it is DownloadStatus.DownloadFailed }
        .let { it is DownloadStatus.DownloadCompleted }

    /** The model's answer to [prompt], waiting out another app's prompt a few times before giving up as busy. */
    suspend fun generate(prompt: String): String {
        var attempt = 0
        while (true) {
            try {
                return model.generateContent(prompt).candidates.firstOrNull()?.text.orEmpty()
            } catch (e: GenAiException) {
                if (e.errorCode != GenAiException.ErrorCode.BUSY || ++attempt > BUSY_RETRIES) throw e
                delay(e.retryDelay?.toMillis() ?: BUSY_WAIT_MS)
            }
        }
    }

    private companion object {
        const val BUSY_RETRIES = 3
        const val BUSY_WAIT_MS = 1_000L
    }
}
