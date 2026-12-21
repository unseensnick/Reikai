package reikai.presentation.translate

import androidx.compose.runtime.Composable
import dev.icerock.moko.resources.StringResource
import reikai.translate.engine.AiEngine
import reikai.translate.engine.CustomHttpEngine
import reikai.translate.engine.LibreTranslateEngine
import reikai.translate.engine.TranslationEngine
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

/**
 * What using [engine] takes, as the engine list says beside its name, so a first-time user sees what costs before the
 * first ask does: on the device, free, the user's own key (which a service may charge), or the user's server or a key that may charge.
 */
internal fun engineCue(engine: TranslationEngine): StringResource = when {
    engine.isOffline -> MR.strings.translation_engine_cue_device
    engine is AiEngine || engine is CustomHttpEngine || engine is LibreTranslateEngine ->
        MR.strings.translation_engine_cue_server
    engine.requiresApiKey -> MR.strings.translation_engine_cue_key
    else -> MR.strings.translation_engine_cue_free
}

/** [engine]'s name in the engine list, with what using it takes; [aiLabel] names the AI engine, whose own name is its provider's. */
@Composable
internal fun engineLabel(engine: TranslationEngine, aiLabel: String): String =
    stringResource(
        MR.strings.translation_engine_with_cue,
        if (engine is AiEngine) aiLabel else engine.name,
        stringResource(engineCue(engine)),
    )
