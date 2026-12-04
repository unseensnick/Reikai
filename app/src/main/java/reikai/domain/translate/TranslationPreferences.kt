package reikai.domain.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * Novel translation's settings, ported from Tsundoku's `TranslationPreferences` (tsundoku d73638cd0, Apache-2.0).
 * Keys and service addresses are private keys, as tracker logins are (`TrackPreferences`), so a backup carries them
 * only with Private settings ticked.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationPreferences(private val preferenceStore: PreferenceStore) {

    /** Pause between two requests to one network engine. */
    fun requestDelayMs() = preferenceStore.getInt("translation_request_delay_ms", 500)

    fun deepLApiKey() = secret("translation_deepl_api_key", "")

    fun googleApiKey() = secret("translation_google_api_key", "")

    fun libreTranslateUrl() = secret("translation_libretranslate_url", "https://libretranslate.com/translate")

    fun libreTranslateApiKey() = secret("translation_libretranslate_api_key", "")

    /** The OpenAI-compatible engine's provider preset, by [reikai.novel.translate.engine.AiPreset] name. */
    fun aiPreset() = preferenceStore.getString("translation_ai_preset", "OPENAI")

    /** Blank means the preset's own address. */
    fun aiBaseUrl() = secret("translation_ai_base_url", "")

    fun aiApiKey() = secret("translation_ai_api_key", "")

    /** Blank means the preset's own default model. */
    fun aiModel() = preferenceStore.getString("translation_ai_model", "")

    private fun secret(key: String, default: String) = preferenceStore.getString(Preference.privateKey(key), default)
}
