package reikai.translate.engine

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import logcat.LogPriority
import reikai.domain.reader.ChapterRetryCooldown
import reikai.domain.reader.ChapterRetryCooldown.mayRetryUnprompted
import reikai.translate.ModelsState
import reikai.translate.mlkit.GeminiNano
import reikai.translate.mlkit.NanoStatus
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Gemini Nano on the device, free and offline, on the phones Google lists only; elsewhere it says it cannot
 * translate. A small on-device model keeps neither tags nor a JSON contract, so each paragraph is its own plain
 * prompt, and AICore answers one prompt at a time, refusing a second as busy.
 */
class GeminiNanoEngine(
    private val nano: GeminiNano,
    private val scope: CoroutineScope,
    /** Returns once the model may be fetched over the network there is, as Wi-Fi only allows; AICore has no such rule. */
    private val networkAllows: suspend () -> Unit,
    // Monotonic uptime, which a failed fetch is timed by; a test passes its scheduler's
    private val now: () -> Long = SystemClock::elapsedRealtime,
) : TranslationEngine {

    override val id = ID
    override val name = "Gemini Nano"
    override val requiresApiKey = false
    override val isOffline = true
    override val tags = TagHandling.NONE

    /** Where the model this engine fetched stands: missing until a fetch starts, then on its way, landed or failed. */
    val models: StateFlow<ModelsState>
        field = MutableStateFlow(ModelsState.MISSING)

    /** Emits as a fetch ends, landed or failed, so a chapter waiting on it is planned again; see [MlKitEngine]. */
    val modelsChanged: Flow<Unit>
        field = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    @Volatile private var failure: ChapterRetryCooldown.Failure? = null

    // One prompt in flight for the whole app: the reader, its prefetch and the queue all share this engine
    private val oneAtATime = Mutex()

    override fun isConfigured() = nano.included

    override fun settings() = listOf(EngineSetting.Note(MR.strings.pref_translation_nano_note))

    override suspend fun isAvailable() = status() != NanoStatus.UNAVAILABLE

    override suspend fun readiness(from: String, to: String): Readiness = when (val status = status()) {
        NanoStatus.AVAILABLE -> Readiness.READY
        // A download AICore started on its own is followed too, so the chapter waiting on it learns when it lands
        NanoStatus.DOWNLOADABLE, NanoStatus.DOWNLOADING -> if (
            models.value == ModelsState.FAILED && !mayRetryUnprompted(failure, now())
        ) {
            // Left alone for a while after it failed, or every chapter its failure woke would fetch it again at once
            Readiness.FAILED
        } else {
            Readiness.DOWNLOADING.also { fetch(startedByAiCore = status == NanoStatus.DOWNLOADING) }
        }
        NanoStatus.UNAVAILABLE -> Readiness.UNSUPPORTED
    }

    // One paragraph a request, so a paragraph AICore refuses costs none of those it answered before
    override val batchCount = 1

    @EngineTransport
    override suspend fun translate(request: TranslationRequest): TranslationResult.Sent = try {
        TranslationResult.Success(request.texts.map { text -> if (text.isBlank()) text else ask(text, request) })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TranslationResult.Error(e.message ?: e.javaClass.simpleName)
    }

    // AICore runs it only on the phones Google lists; elsewhere it throws, and a restored Nano selection still asks
    private suspend fun status() = try {
        nano.status()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        NanoStatus.UNAVAILABLE
    }

    private suspend fun ask(text: String, request: TranslationRequest): String {
        val prompt = "Translate the following text from ${AiEngine.languageName(request.from)} to " +
            "${AiEngine.languageName(request.to)}. Reply with only the translation, nothing else.\n\n" + text
        return oneAtATime.withLock { nano.generate(prompt) }.trim()
    }

    /** A failed model is fetched again as a chapter next asks for it, without waiting out the cooldown. */
    fun retryModels() = models.update { if (it == ModelsState.FAILED) ModelsState.MISSING else it }

    private fun fetch(startedByAiCore: Boolean) {
        if (models.getAndUpdate { ModelsState.DOWNLOADING } == ModelsState.DOWNLOADING) return
        scope.launch {
            val ended = try {
                // One AICore already runs on its own terms is followed at once, so its landing is heard
                if (!startedByAiCore) networkAllows()
                // AICore answers false for a download it could not finish, which is a failure as much as a throw
                if (nano.download()) ModelsState.READY else ModelsState.FAILED
            } catch (e: CancellationException) {
                models.value = ModelsState.MISSING
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Downloading Gemini Nano failed" }
                ModelsState.FAILED
            }
            // Before the state, so a FAILED that readiness sees always has its time
            if (ended == ModelsState.FAILED) failure = ChapterRetryCooldown.Failure(now(), null)
            models.value = ended
            modelsChanged.tryEmit(Unit)
        }
    }

    companion object {
        const val ID = 11L
    }
}
