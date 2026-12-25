package reikai.translate.engine

import reikai.domain.translate.TranslationPreferences
import reikai.translate.engine.TranslationResult.ErrorCode

/** Stands in where no engine is picked, so what a chapter was translated by before is still read. It answers nothing. */
object NoEngine : TranslationEngine {
    override val id = TranslationPreferences.NO_ENGINE
    override val name = ""
    override val requiresApiKey = false
    override val isOffline = true
    override val tags = TagHandling.NONE

    @EngineTransport
    override suspend fun translate(request: TranslationRequest): TranslationResult =
        TranslationResult.Error("No engine is set up", ErrorCode.API_KEY_MISSING)
}
