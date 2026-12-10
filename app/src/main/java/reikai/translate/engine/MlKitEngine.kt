package reikai.translate.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import reikai.domain.translate.TranslationPreferences
import reikai.translate.ModelsState
import reikai.translate.mlkit.MlKitTranslator
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Google's on-device translation: free, offline once a language's model is on the device, plain text only (every
 * marker the spike tried came back mangled), so every unit goes through the kernel's fallback. A missing model is
 * fetched in the background and the chapter shown as its original until [modelsChanged] says where it stands.
 */
class MlKitEngine(
    private val translator: MlKitTranslator,
    private val preferences: TranslationPreferences,
    private val scope: CoroutineScope,
) : TranslationEngine {

    override val id = ID
    override val name = "ML Kit"
    override val requiresApiKey = false
    override val isOffline = true
    override val tags = TagHandling.NONE

    /** Each language model this engine fetched, by language tag: on its way, landed, or failed. */
    val models: StateFlow<Map<String, ModelsState>>
        field = MutableStateFlow(emptyMap())

    /**
     * Emits as a fetch ends, landed or failed, so a chapter waiting on it is planned again. Not as one starts: every
     * emission restarts the queue's running chapters and redraws an open novel page.
     */
    val modelsChanged: Flow<Unit>
        field = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    override fun isConfigured() = translator.included

    override fun settings() = listOf(
        EngineSetting.LanguageModels,
        EngineSetting.Note(MR.strings.pref_translation_mlkit_note),
    )

    override suspend fun readiness(from: String, to: String): Readiness {
        if (!translator.supports(from) || !translator.supports(to)) return Readiness.UNSUPPORTED
        val missing = listOf(from, to).filterNot { translator.isDownloaded(it) }
        if (missing.isEmpty()) return Readiness.READY
        // Not fetched again until asked ([retryModels]), or every chapter waiting on it would retry it in a loop
        if (missing.any { models.value[it] == ModelsState.FAILED }) return Readiness.FAILED
        missing.forEach(::fetch)
        return Readiness.DOWNLOADING
    }

    /** A failed language model is fetched again as a chapter next asks for it. */
    fun retryModels() = models.update { all -> all.filterValues { it != ModelsState.FAILED } }

    override suspend fun translate(request: TranslationRequest): TranslationResult = try {
        TranslationResult.Success(translator.translate(request.texts, request.from, request.to))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TranslationResult.Error(e.message.orEmpty())
    }

    private fun fetch(language: String) {
        var started = false
        models.update { all ->
            started = all[language] != ModelsState.DOWNLOADING
            if (started) all + (language to ModelsState.DOWNLOADING) else all
        }
        if (!started) return
        scope.launch {
            val now = try {
                translator.download(language, preferences.modelsWifiOnly().get())
                ModelsState.READY
            } catch (e: CancellationException) {
                models.update { it - language }
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Downloading the $language translation model failed" }
                ModelsState.FAILED
            }
            models.update { it + (language to now) }
            modelsChanged.tryEmit(Unit)
        }
    }

    companion object {
        const val ID = TranslationPreferences.MLKIT_ENGINE
    }
}
