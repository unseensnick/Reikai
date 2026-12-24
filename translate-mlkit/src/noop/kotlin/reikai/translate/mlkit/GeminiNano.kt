package reikai.translate.mlkit

/** A FOSS build's stand-in: no Google code, so there is no model on the device. */
class GeminiNano {

    val included = MlKitBuild.INCLUDED

    suspend fun status(): NanoStatus = NanoStatus.UNAVAILABLE

    suspend fun download(): Boolean = false

    suspend fun generate(prompt: String): String = error("Not in this build")
}
