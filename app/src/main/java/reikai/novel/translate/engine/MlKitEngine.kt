package reikai.novel.translate.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import logcat.LogPriority
import reikai.domain.translate.TranslationPreferences
import reikai.translate.mlkit.MlKitTranslator
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR

/**
 * Google's on-device translation: free, offline once a language's model is on the device, plain text only (every
 * marker the spike tried came back mangled), so every unit goes through the kernel's fallback. A missing model is
 * fetched in the background and the chapter shown as its original until [modelsReady] says it has landed.
 */
class MlKitEngine(
    private val translator: MlKitTranslator,
    private val preferences: TranslationPreferences,
    private val scope: CoroutineScope,
) : TranslationEngine {

    override val id = ID
    override val name = "ML Kit"
    override val requiresApiKey = false
    override val isRateLimited = false
    override val isOffline = true
    override val tags = TagHandling.NONE

    val modelsReady: SharedFlow<Unit>
        field = MutableSharedFlow(extraBufferCapacity = 1)

    private val fetching = mutableSetOf<String>()

    override fun isConfigured() = translator.included

    override fun settings() = listOf(
        EngineSetting.LanguageModels,
        EngineSetting.Switch(preferences.mlKitWifiOnly(), MR.strings.pref_translation_mlkit_wifi_only),
        EngineSetting.Note(MR.strings.pref_translation_mlkit_note),
    )

    override suspend fun readiness(from: String, to: String): Readiness {
        if (!translator.supports(from) || !translator.supports(to)) return Readiness.UNSUPPORTED
        val missing = listOf(from, to).filter { it !in translator.downloaded() }
        if (missing.isEmpty()) return Readiness.READY
        missing.forEach(::fetch)
        return Readiness.DOWNLOADING
    }

    override suspend fun translate(request: TranslationRequest): TranslationResult = try {
        TranslationResult.Success(translator.translate(request.texts, request.from, request.to))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TranslationResult.Error(e.message.orEmpty())
    }

    private fun fetch(language: String) {
        if (!synchronized(fetching) { fetching.add(language) }) return
        scope.launch {
            try {
                translator.download(language, preferences.mlKitWifiOnly().get())
                modelsReady.tryEmit(Unit)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Downloading the $language translation model failed" }
            } finally {
                synchronized(fetching) { fetching.remove(language) }
            }
        }
    }

    companion object {
        const val ID = TranslationPreferences.MLKIT_ENGINE
    }
}
