package reikai.translate.engine

import dev.icerock.moko.resources.StringResource
import tachiyomi.core.common.preference.Preference

/**
 * One setting an engine shows under its name in Settings > Translation, as data the screen draws, so a new engine
 * brings its own settings rather than a branch in the screen. Prompts are not here: the screen adds them for any
 * engine that [TranslationEngine.takesPrompt].
 */
sealed interface EngineSetting {
    /** One of [entries], by the value stored. */
    data class Choice(
        val preference: Preference<String>,
        val title: StringResource,
        val entries: Map<String, String>,
    ) : EngineSetting

    /** One of [entries] by the value stored, each named by a string of the app's, where [Choice] shows the value's own. */
    data class Options(
        val preference: Preference<String>,
        val title: StringResource,
        val entries: Map<String, StringResource>,
    ) : EngineSetting

    /** A server address; blank means [default], and a null [default] shows no hint of one. */
    data class Address(val preference: Preference<String>, val default: String? = null) : EngineSetting

    /** Shown by its last characters only, as the screen may be on show. */
    data class Key(val preference: Preference<String>) : EngineSetting

    /** The model asked for; blank means [default]. [recommended] heads the picker where the server lists them. */
    data class Model(
        val preference: Preference<String>,
        val default: String,
        val recommended: List<String> = emptyList(),
    ) : EngineSetting

    /** Free text, shown as written unless [hidden], when only whether it is set shows. */
    data class Text(
        val preference: Preference<String>,
        val title: StringResource,
        val hidden: Boolean = false,
    ) : EngineSetting

    data class Note(val text: StringResource) : EngineSetting

    /** The language models on the device, each deletable. */
    data object LanguageModels : EngineSetting
}
