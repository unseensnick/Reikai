package reikai.translate.engine

import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.MR

/**
 * What each engine sends and where, with the terms and privacy policy that apply there, as About translation lists
 * them: an AI engine once per provider. [title] is the engine's own name, so the page and the picker agree.
 */
enum class EngineService(
    val engineId: Long,
    val title: String,
    val sent: StringResource,
    val sentTo: String? = null,
    val terms: String? = null,
    val privacy: String? = null,
) {
    ML_KIT(
        MlKitEngine.ID,
        "ML Kit",
        MR.strings.engine_sent_on_phone,
        terms = "https://developers.google.com/ml-kit/terms",
        privacy = GOOGLE_PRIVACY,
    ),
    GEMINI_NANO(
        GeminiNanoEngine.ID,
        "Gemini Nano",
        MR.strings.engine_sent_on_phone,
        terms = "https://developers.google.com/ml-kit/genai-terms",
        privacy = GOOGLE_PRIVACY,
    ),
    GOOGLE_FREE(
        GoogleFreeEngine.ID,
        GoogleFreeEngine.NAME,
        MR.strings.engine_sent_text,
        "Google",
        "https://policies.google.com/terms",
        GOOGLE_PRIVACY,
    ),
    GOOGLE_CLOUD(
        GoogleCloudEngine.ID,
        GoogleCloudEngine.NAME,
        MR.strings.engine_sent_text,
        "Google Cloud",
        "https://cloud.google.com/terms",
        "https://cloud.google.com/terms/cloud-privacy-notice",
    ),
    DEEPL(
        DeepLEngine.ID,
        "DeepL",
        MR.strings.engine_sent_deepl,
        terms = "https://www.deepl.com/en/pro-license",
        privacy = "https://www.deepl.com/en/privacy",
    ),
    LIBRETRANSLATE(LibreTranslateEngine.ID, "LibreTranslate", MR.strings.engine_sent_own_server),
    CUSTOM_HTTP(CustomHttpEngine.ID, "Custom HTTP", MR.strings.engine_sent_own_server),
    CLAUDE(
        ClaudeEngine.ID,
        "Claude",
        MR.strings.engine_sent_pages,
        "Anthropic",
        "https://www.anthropic.com/legal/commercial-terms",
        "https://www.anthropic.com/legal/privacy",
    ),
    OPENAI(
        AiEngine.ID,
        "OpenAI",
        MR.strings.engine_sent_pages,
        "OpenAI",
        "https://openai.com/policies/services-agreement/",
        "https://openai.com/policies/privacy-policy/",
    ),
    DEEPSEEK(
        AiEngine.ID,
        "DeepSeek",
        MR.strings.engine_sent_pages_trains,
        "DeepSeek",
        "https://cdn.deepseek.com/policies/en-US/deepseek-open-platform-terms-of-service.html",
        "https://cdn.deepseek.com/policies/en-US/deepseek-privacy-policy.html",
    ),
    NVIDIA_NIM(
        AiEngine.ID,
        "NVIDIA NIM",
        MR.strings.engine_sent_pages,
        "NVIDIA",
        "https://www.nvidia.com/en-us/agreements/trial-service/",
        "https://www.nvidia.com/en-us/about-nvidia/privacy-policy/",
    ),
    OPENROUTER(
        AiEngine.ID,
        "OpenRouter",
        MR.strings.engine_sent_pages_provider,
        "OpenRouter",
        "https://openrouter.ai/terms",
        "https://openrouter.ai/privacy",
    ),
    GEMINI(
        AiEngine.ID,
        "Gemini",
        MR.strings.engine_sent_gemini,
        terms = "https://aistudio.google.com/docs/terms",
        privacy = GOOGLE_PRIVACY,
    ),
    HUGGINGFACE(
        AiEngine.ID,
        "Hugging Face",
        MR.strings.engine_sent_pages_provider,
        "Hugging Face",
        "https://huggingface.co/terms-of-service",
        "https://huggingface.co/privacy",
    ),
    OLLAMA(AiEngine.ID, "Ollama", MR.strings.engine_sent_own_server_pages),
    OTHER(AiEngine.ID, "Other", MR.strings.engine_sent_own_server_pages),
}

private const val GOOGLE_PRIVACY = "https://policies.google.com/privacy"
