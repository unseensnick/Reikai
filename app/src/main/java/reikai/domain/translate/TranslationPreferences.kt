package reikai.domain.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import reikai.translate.engine.AiPreset
import reikai.translate.mlkit.MlKitBuild
import reikai.translate.page.RegionKind
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * Translation's settings, manga and novels alike, ported from Tsundoku's `TranslationPreferences` (tsundoku d73638cd0, Apache-2.0).
 * Keys and service addresses are private keys, as tracker logins are (`TrackPreferences`), so a backup carries them
 * only with Private settings ticked.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationPreferences(
    private val preferenceStore: PreferenceStore,
    private val appLanguage: AppLanguage,
) {

    /**
     * Translation as a whole, off by default: while off every translation surface is hidden and nothing is translated,
     * and Reset leaves it alone, so resetting never turns the feature away.
     */
    fun enabled() = preferenceStore.getBoolean("translation_enabled", false)

    /** Translate novels not in your language; off by default, so nothing is translated until asked. */
    fun translateNovels() = preferenceStore.getBoolean("translation_novels_enabled", false)

    /** Translate manga pages not in your language, the manga default beside [translateNovels]; off by default. */
    fun translateMangaPages() = preferenceStore.getBoolean("translation_manga_pages_enabled", false)

    /**
     * What reads a manga page: [PAGE_READER_PHONE], the free models on the phone; [PAGE_READER_SAME], the text engine
     * where it reads images; or an engine of its own, [PAGE_READER_AI] or [PAGE_READER_CLAUDE].
     */
    fun pageReader() = preferenceStore.getString("translation_page_reader", PAGE_READER_PHONE)

    /** The page reader's own provider preset; its address and key are the preset's, shared with the text engine. */
    fun pageAiPreset() = preferenceStore.getString("translation_page_ai_preset", "OPENAI")

    /** The page reader's model on [preset]; blank means the preset's own default. */
    fun pageAiModel(preset: String) = preferenceStore.getString("translation_page_ai_model_$preset", "")

    /** Whether the page reader's model on [preset] thinks: [THINKING_AUTO], [THINKING_OFF] or [THINKING_ON]. */
    fun pageAiThinking(
        preset: String,
    ) = preferenceStore.getString("translation_page_ai_thinking_$preset", THINKING_AUTO)

    /**
     * Who finds a page's bubbles for an engine reader: [BUBBLES_AUTO], the phone for a model on the user's own
     * machine and the model for one in the cloud; [BUBBLES_MODEL]; or [BUBBLES_PHONE], its detector.
     */
    fun pageBubbles() = preferenceStore.getString("translation_page_bubbles", BUBBLES_AUTO)

    /**
     * Check readings: an engine reader's transcription of each region set against the phone's two recognisers, and
     * read again where both doubt it. Off by default, since it fetches about 135 MB and a re-read can cost.
     */
    fun pageCheckReadings() = preferenceStore.getBoolean("translation_page_check_readings", false)

    /** The page reader's Claude model; blank means the engine's default. */
    fun pageClaudeModel() = preferenceStore.getString("translation_page_claude_model", "")

    /** The font a manga page is lettered in: any the novel reader offers, by its family, or blank for Comic Neue Bold. */
    fun letteringFont() = preferenceStore.getString("translation_lettering_font", "")

    /** The font drawn lettering's English is set in: any the novel reader offers, or blank for Kaushan Script. */
    fun drawnFont() = preferenceStore.getString("translation_drawn_font", "")

    /** The font a page's captions are lettered in; blank for the lettering font. */
    fun captionFont() = preferenceStore.getString("translation_caption_font", "")

    /** How readily the page detector takes something for text: [LESS], [NORMAL] or [MORE]. */
    fun pageFindText() = preferenceStore.getString("translation_page_find_text", NORMAL)

    /** How far a page's erase reaches past its text: [LESS], [NORMAL] or [MORE]. */
    fun pageEraseAround() = preferenceStore.getString("translation_page_erase_around", NORMAL)

    /** The kinds of text a raw manga page has lettered, by [RegionKind] name; the rest is left as drawn. */
    fun pageKinds() = preferenceStore.getStringSet(
        "translation_page_kinds",
        RegionKind.entries.map { it.name }.toSet(),
    )

    /** The engine in use, by its id: ML Kit by default where the build carries it, else none until one is picked. */
    fun engineId() = preferenceStore.getLong(
        "translation_engine_id",
        if (MlKitBuild.INCLUDED) MLKIT_ENGINE else NO_ENGINE,
    )

    /** The engine that takes over a chapter the picked one fails; none by default. */
    fun backupEngineId() = preferenceStore.getLong("translation_backup_engine_id", NO_ENGINE)

    /** Blank means the app's language, which is the device's unless the user picked one for the app. */
    fun targetLanguage() = preferenceStore.getString("translation_target_language", "")

    /** The language translated into, the app's where none is set, whether or not a screen was ever opened. */
    fun targetOrDevice(): String = targetLanguage().get().ifBlank { appLanguage.code() }

    /** Translate titles in browse, for display only. */
    fun translateTitles() = preferenceStore.getBoolean("translation_titles", false)

    /** Translate a details page as it opens, its chapter names too, on an engine that costs nothing. */
    fun translateDetailsPages() = preferenceStore.getBoolean("translation_details_pages", false)

    /** Each chapter's name translated in a request of its own, with no names asked for, as some models keep a title
     *  that sits beside its text. */
    fun translateChapterNames() = preferenceStore.getBoolean("translation_chapter_names", false)

    /** The language manga and novels are translated from, [ChapterTranslationService.AUTO] to read it from each series. */
    fun sourceLanguage() = preferenceStore.getString("translation_source_language", "auto")

    /** Each translated paragraph shown under its original in the reader; display only, so no answer changes. */
    fun bilingual() = preferenceStore.getBoolean("translation_bilingual", false)

    /** How many units one request carries. */
    fun chunkSize() = preferenceStore.getInt("translation_chunk_size", 20)

    /** How many paragraphs before each request an AI engine reads, so a name or a tone carries across requests. */
    fun contextParagraphs() = preferenceStore.getInt("translation_context_paragraphs", 3)

    /** Queue each downloaded chapter of a series set to translate, so it opens translated. */
    fun translateDownloads() = preferenceStore.getBoolean("translation_downloads", false)

    /** Learned characters turned down for a character sheet, as `type:entry:name`; app state, not a setting. */
    fun characterOffersDismissed() =
        preferenceStore.getStringSet(Preference.appStateKey("translation_character_offers_dismissed"), emptySet())

    /** Whether the background queue is paused; app state, not a setting. */
    fun queuePaused() = preferenceStore.getBoolean(Preference.appStateKey("translation_queue_paused"), false)

    /** Whether what paused the queue is an engine that charges running past its length limit. */
    fun queueRanAway() = preferenceStore.getBoolean(Preference.appStateKey("translation_queue_ran_away"), false)

    /** Models (ML Kit's language packs, the manga page models) download only on Wi-Fi; the key is ML Kit's. */
    fun modelsWifiOnly() = preferenceStore.getBoolean("translation_mlkit_wifi_only", false)

    /** Pause between two requests to one network engine. */
    fun requestDelayMs() = preferenceStore.getInt("translation_request_delay_ms", 500)

    /** Paragraphs per request for the engine [engineId], over the global count; 0 follows it. */
    fun engineChunkSize(engineId: Long) = preferenceStore.getInt("$ENGINE_CHUNK$engineId", 0)

    /** Earlier paragraphs sent along to the engine [engineId], over the global count; -1 follows it. */
    fun engineContext(engineId: Long) = preferenceStore.getInt("$ENGINE_CONTEXT$engineId", -1)

    /** Translating more chapters than this at once from a details page asks first, on a free engine too; 0 never asks. */
    fun askAboveChapters() = preferenceStore.getInt("translation_ask_above_chapters", 10)

    /** How many chapters the background queue translates at once; requests to one engine stay spaced by the delay. */
    fun parallelChapters() = preferenceStore.getInt("translation_parallel_chapters", 1)

    /** How long one request to a network engine may take; a model on a home server can be slow to answer. */
    fun requestTimeoutSeconds() = preferenceStore.getInt("translation_request_timeout_seconds", 120)

    fun deepLApiKey() = secret("translation_deepl_api_key", "")

    fun googleApiKey() = secret("translation_google_api_key", "")

    fun libreTranslateUrl() = secret("translation_libretranslate_url", "https://libretranslate.com/translate")

    fun libreTranslateApiKey() = secret("translation_libretranslate_api_key", "")

    // A service of the user's own: where it is, how it is asked, and where its answer is read

    fun customHttpUrl() = secret("translation_custom_http_url", "")

    fun customHttpApiKey() = secret("translation_custom_http_api_key", "")

    /** The user's own word that the service behind Custom HTTP charges, for a key the charging rule cannot see. */
    fun customHttpCharges() = preferenceStore.getBoolean("translation_custom_http_charges", false)

    /** POST or GET. */
    fun customHttpMethod() = preferenceStore.getString("translation_custom_http_method", "POST")

    /** `Name: value`, one a line; private, since one may carry a token. */
    fun customHttpHeaders() = secret("translation_custom_http_headers", "")

    /**
     * Each engine address's key, with every credential the engine sends there, so a restore moves an address only
     * where none of this device's would follow: a backup carrying an address but not its key would send ours to it.
     */
    fun addressCredentials(): Map<String, List<Preference<String>>> = mapOf(
        libreTranslateUrl().key() to listOf(libreTranslateApiKey()),
        customHttpUrl().key() to listOf(customHttpApiKey(), customHttpHeaders(), customHttpTemplate()),
    ) + AiPreset.entries.associate { aiBaseUrl(it.name).key() to listOf(aiApiKey(it.name)) }

    /** The request body; private, since a key may be typed into it. */
    fun customHttpTemplate() = secret(
        CUSTOM_HTTP_TEMPLATE_KEY,
        "{\"q\": {texts}, \"source\": \"{source}\", \"target\": \"{target}\"}",
    )

    /** Where the translations are in the answer: names and `[n]` indexes, `data.translations[0]`; blank for all of it. */
    fun customHttpPath() = preferenceStore.getString("translation_custom_http_path", "translatedText")

    fun claudeApiKey() = secret("translation_claude_api_key", "")

    /** Claude's model; blank means the engine's default. */
    fun claudeModel() = preferenceStore.getString("translation_claude_model", "")

    /** The OpenAI-compatible engine's provider preset, by [reikai.translate.engine.AiPreset] name. */
    fun aiPreset() = preferenceStore.getString("translation_ai_preset", "OPENAI")

    // Per preset, so switching provider never sends one provider's key to another's address

    /** [preset]'s server address; blank means the preset's own. */
    fun aiBaseUrl(preset: String) = secret("translation_ai_base_url_$preset", "")

    fun aiApiKey(preset: String) = secret("translation_ai_api_key_$preset", "")

    /** The user's own word that [preset]'s server charges; offered for Other, whose server the app cannot know. */
    fun aiCharges(preset: String) = preferenceStore.getBoolean("translation_ai_charges_$preset", false)

    /** Every service the user can say charges, which a restore may switch on and never off, or its ask would go. */
    fun chargeSwitches(): List<Preference<Boolean>> =
        listOf(customHttpCharges()) + AiPreset.entries.map { aiCharges(it.name) }

    /** [preset]'s model; blank means the preset's own default. */
    fun aiModel(preset: String) = preferenceStore.getString("translation_ai_model_$preset", "")

    /** Whether [preset]'s model thinks before it answers: [THINKING_AUTO], [THINKING_OFF] or [THINKING_ON]. */
    fun aiThinking(preset: String) = preferenceStore.getString("translation_ai_thinking_$preset", THINKING_AUTO)

    /** The saved prompts for an AI engine, the built-in ones until the user changes the list. */
    fun prompts() = preferenceStore.getObjectFromString(
        "translation_prompts",
        TranslationPrompt.BUILT_IN,
        TranslationPrompt::encode,
        TranslationPrompt::decode,
    )

    /** The prompt a series with none of its own uses; never a rewrite prompt. */
    fun promptId() = preferenceStore.getString("translation_prompt_id", TranslationPrompt.TRANSLATE)

    /** What a translate prompt is told of tone, of what is being read and of the original's style ([PromptStyle]). */
    fun promptTone() = preferenceStore.getString("translation_prompt_tone", PromptStyle.NEUTRAL)

    fun promptContent() = preferenceStore.getString("translation_prompt_content", PromptStyle.GENERAL)

    fun promptPreserveStyle() = preferenceStore.getBoolean("translation_prompt_preserve_style", false)

    /** The rewrite prompt Improve English uses where a series picks none, blank for off ([ImproveEnglish]). */
    fun improveEnglish() = preferenceStore.getString("translation_improve_english", "")

    /**
     * Emits when any translation setting is written, an engine's key or address included, so a listener compares
     * what it reads rather than keeping its own list of the settings that matter.
     */
    fun changes(): Flow<Unit> = preferenceStore.changedKeys()
        .filter { key -> key == null || KEY_PREFIXES.any { key.startsWith(it) } }
        .map { }

    /**
     * Every setting back to its default. An engine's setup stays: keys and addresses (private keys), models, the
     * Custom HTTP request and the user's prompts, so Reset never undoes work the user typed in.
     */
    fun resetToDefaults() {
        listOf(
            translateNovels(), translateMangaPages(), engineId(), backupEngineId(), targetLanguage(), translateTitles(),
            translateDetailsPages(), translateChapterNames(), sourceLanguage(), bilingual(), chunkSize(),
            contextParagraphs(),
            translateDownloads(), modelsWifiOnly(), requestDelayMs(), parallelChapters(), requestTimeoutSeconds(),
            promptId(), improveEnglish(), letteringFont(), drawnFont(), captionFont(), pageFindText(),
            pageEraseAround(), pageKinds(), pageReader(),
            pageBubbles(), pageCheckReadings(), askAboveChapters(), promptTone(), promptContent(),
            promptPreserveStyle(),
        ).forEach { it.delete() }
        // Every engine's own, by the engine's id
        for (key in preferenceStore.getAll().keys) {
            if (key.startsWith(ENGINE_CHUNK)) preferenceStore.getInt(key, 0).delete()
            if (key.startsWith(ENGINE_CONTEXT)) preferenceStore.getInt(key, -1).delete()
        }
    }

    companion object {
        /** The request body's key; before it was private, a plain one (`CustomHttpTemplatePrivateMigration`). */
        const val CUSTOM_HTTP_TEMPLATE_KEY = "translation_custom_http_template"

        const val LESS = "less"
        const val NORMAL = "normal"
        const val MORE = "more"

        const val NO_ENGINE = -1L

        private const val ENGINE_CHUNK = "translation_chunk_size_of_"
        private const val ENGINE_CONTEXT = "translation_context_of_"
        const val MLKIT_ENGINE = 100L

        const val PAGE_READER_PHONE = "phone"
        const val PAGE_READER_SAME = "same"
        const val PAGE_READER_AI = "ai"
        const val PAGE_READER_CLAUDE = "claude"

        const val BUBBLES_AUTO = "auto"
        const val BUBBLES_MODEL = "model"
        const val BUBBLES_PHONE = "phone"

        // Automatic leaves a model its server's way, but for a Qwen on the user's own server, which reads worse thinking
        const val THINKING_AUTO = "auto"
        const val THINKING_OFF = "off"
        const val THINKING_ON = "on"

        // Every key above starts with one of these; the queue's paused state is app state, not a setting
        private val KEY_PREFIXES = listOf(KEY_PREFIX, Preference.privateKey(KEY_PREFIX))
        private const val KEY_PREFIX = "translation_"
    }

    private fun secret(key: String, default: String) = preferenceStore.getString(Preference.privateKey(key), default)
}
