package reikai.domain.translate

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.presentation.recents.EmittingPreferenceStore

class TranslationPreferencesResetTest {

    private val prefs = TranslationPreferences(EmittingPreferenceStore())

    @Test
    fun `reset returns every setting to its default and keeps what the user typed in for an engine`() {
        prefs.translateNovels().set(true)
        prefs.chunkSize().set(80)
        prefs.sourceLanguage().set("ja")
        prefs.claudeApiKey().set("key")
        prefs.aiBaseUrl("CUSTOM").set("http://10.10.1.14:1234/v1")
        prefs.aiModel("CUSTOM").set("qwen")
        prefs.customHttpTemplate().set("{\"text\": {text}}")
        prefs.prompts().set(listOf(TranslationPrompt("mine", "Mine", "Translate gently")))

        prefs.resetToDefaults()

        prefs.translateNovels().get() shouldBe false
        prefs.chunkSize().get() shouldBe 20
        prefs.sourceLanguage().get() shouldBe "auto"
        prefs.claudeApiKey().get() shouldBe "key"
        prefs.aiBaseUrl("CUSTOM").get() shouldBe "http://10.10.1.14:1234/v1"
        prefs.aiModel("CUSTOM").get() shouldBe "qwen"
        prefs.customHttpTemplate().get() shouldBe "{\"text\": {text}}"
        prefs.prompts().get().map { it.id } shouldBe listOf("mine")
    }
}
