package reikai.translate.mlkit

import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Google's on-device translation. One translator per language pair is shared by every caller and closed once the
 * pair has been idle for a minute, since a closed one throws and an open one holds its model in memory. A model is
 * checked before use ([isDownloaded]) so nothing waits on a download it did not ask for.
 */
class MlKitTranslator(scope: CoroutineScope) {

    val included = MlKitBuild.INCLUDED

    private val translators = SharedHandles<Pair<String, String>, Translator>(
        scope,
        IDLE_MILLIS,
        open = { (source, target) ->
            Translation.getClient(
                TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build(),
            )
        },
        close = Translator::close,
    )

    private val identifier: LanguageIdentifier by lazy {
        LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.5f).build())
    }

    fun supports(language: String): Boolean = TranslateLanguage.fromLanguageTag(language) != null

    // ML Kit reports no change, so every download and delete goes through it
    private val onDevice = OnDeviceState(::downloaded)

    /** The ML Kit codes of the models on the device, then after each download or delete however it ends. */
    val downloadedModels: Flow<Set<String>> get() = onDevice.changes

    private suspend fun downloaded(): Set<String> =
        RemoteModelManager.getInstance().getDownloadedModels(TranslateRemoteModel::class.java).await()
            .mapTo(mutableSetOf()) { it.language }

    // By its ML Kit code, which a legacy tag a phone still reports (iw, in, nb) differs from
    suspend fun isDownloaded(language: String): Boolean = TranslateLanguage.fromLanguageTag(language) in downloaded()

    suspend fun download(language: String, wifiOnly: Boolean) {
        val code = TranslateLanguage.fromLanguageTag(language) ?: error("Not translatable on the device: $language")
        val conditions = DownloadConditions.Builder().apply { if (wifiOnly) requireWifi() }.build()
        onDevice.changing {
            RemoteModelManager.getInstance().download(TranslateRemoteModel.Builder(code).build(), conditions).await()
        }
    }

    suspend fun delete(language: String) {
        val code = TranslateLanguage.fromLanguageTag(language) ?: return
        translators.drop { code in it.toList() }
        onDevice.changing {
            RemoteModelManager.getInstance().deleteDownloadedModel(TranslateRemoteModel.Builder(code).build()).await()
        }
    }

    /** [texts] translated together, in flight at once, as the measured 0.54 s against 0.94 s one by one. */
    suspend fun translate(texts: List<String>, from: String, to: String): List<String> {
        val source = TranslateLanguage.fromLanguageTag(from) ?: error("Not translatable on the device: $from")
        val target = TranslateLanguage.fromLanguageTag(to) ?: error("Not translatable on the device: $to")
        return translators.using(source to target) { translator ->
            coroutineScope { texts.map { async { translator.translate(it).await() } }.awaitAll() }
        }
    }

    /** [text]'s language as a tag, or null when it cannot tell. */
    suspend fun identify(text: String): String? =
        identifier.identifyLanguage(text).await().takeIf { it != UNDETERMINED }

    private companion object {
        const val IDLE_MILLIS = 60_000L
        const val UNDETERMINED = "und"
    }
}

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { continuation.resume(it) }
    addOnFailureListener { continuation.resumeWithException(it) }
    // ML Kit cancelling its own task is a failure to the caller, never the caller's coroutine being cancelled
    addOnCanceledListener { continuation.resumeWithException(IllegalStateException("ML Kit cancelled the task")) }
}
