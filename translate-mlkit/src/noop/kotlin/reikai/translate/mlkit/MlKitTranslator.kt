package reikai.translate.mlkit

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** A FOSS build's stand-in: no Google code, so nothing translates on the device and no language is identified. */
@Suppress("UNUSED_PARAMETER")
class MlKitTranslator(scope: CoroutineScope) {

    val included = MlKitBuild.INCLUDED

    fun supports(language: String): Boolean = false

    val downloadedModels: Flow<Set<String>> = flowOf(emptySet())

    suspend fun isDownloaded(language: String): Boolean = false

    suspend fun download(language: String, wifiOnly: Boolean): Unit = error("Not in this build")

    suspend fun delete(language: String) = Unit

    suspend fun translate(texts: List<String>, from: String, to: String): List<String> = error("Not in this build")

    suspend fun identify(text: String): String? = null
}
