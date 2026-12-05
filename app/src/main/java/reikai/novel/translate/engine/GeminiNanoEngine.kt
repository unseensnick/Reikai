package reikai.novel.translate.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import reikai.translate.mlkit.GeminiNano
import reikai.translate.mlkit.NanoStatus
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Gemini Nano on the device, free and offline, on the phones Google lists only; elsewhere it says it cannot
 * translate. A small on-device model keeps neither tags nor a JSON contract, so each paragraph is its own plain
 * prompt, and AICore answers one prompt at a time, refusing a second as busy.
 */
class GeminiNanoEngine(private val nano: GeminiNano, private val scope: CoroutineScope) : TranslationEngine {

    override val id = ID
    override val name = "Gemini Nano"
    override val requiresApiKey = false
    override val isRateLimited = false
    override val isOffline = true
    override val tags = TagHandling.NONE

    val modelsReady: SharedFlow<Unit>
        field = MutableSharedFlow(extraBufferCapacity = 1)

    // One prompt in flight for the whole app: the reader, its prefetch and the queue all share this engine
    private val oneAtATime = Mutex()

    @Volatile private var fetching = false

    override fun isConfigured() = nano.included

    override fun settings() = listOf(EngineSetting.Note(MR.strings.pref_translation_nano_note))

    // AICore runs it only on the phones Google lists; elsewhere it answers that the feature is not found
    override suspend fun isAvailable() = try {
        nano.status() != NanoStatus.UNAVAILABLE
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    override suspend fun readiness(from: String, to: String): Readiness = when (nano.status()) {
        NanoStatus.AVAILABLE -> Readiness.READY
        // A download AICore started on its own is followed too, so the chapter waiting on it learns when it lands
        NanoStatus.DOWNLOADABLE, NanoStatus.DOWNLOADING -> Readiness.DOWNLOADING.also { fetch() }
        NanoStatus.UNAVAILABLE -> Readiness.UNSUPPORTED
    }

    override suspend fun translate(request: TranslationRequest): TranslationResult = try {
        TranslationResult.Success(request.texts.map { text -> if (text.isBlank()) text else ask(text, request) })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TranslationResult.Error(e.message ?: e.javaClass.simpleName)
    }

    private suspend fun ask(text: String, request: TranslationRequest): String {
        val prompt = "Translate the following text from ${AiEngine.languageName(request.from)} to " +
            "${AiEngine.languageName(request.to)}. Reply with only the translation, nothing else.\n\n" + text
        return oneAtATime.withLock { nano.generate(prompt) }.trim()
    }

    private fun fetch() {
        if (fetching) return
        fetching = true
        scope.launch {
            try {
                if (nano.download()) modelsReady.tryEmit(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Downloading Gemini Nano failed" }
            } finally {
                fetching = false
            }
        }
    }

    companion object {
        const val ID = 11L
    }
}
