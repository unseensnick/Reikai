package reikai.domain.translate

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import reikai.presentation.recents.EmittingPreferenceStore
import tachiyomi.core.common.preference.Preference

class TranslationPreferencesResetTest {

    private val prefs = TranslationPreferences(EmittingPreferenceStore())

    // The settings kept per engine, which the two tests below cannot call without its name
    @Test
    fun `reset returns each engine's own counts to the global ones and keeps the server and model typed for it`() {
        prefs.engineChunkSize(9L).set(40)
        prefs.engineContext(10L).set(2)
        prefs.aiBaseUrl("CUSTOM").set("http://10.10.1.14:1234/v1")
        prefs.aiModel("CUSTOM").set("qwen")

        prefs.resetToDefaults()

        (prefs.engineChunkSize(9L).get() to prefs.engineContext(10L).get()) shouldBe (0 to -1)
        (prefs.aiBaseUrl("CUSTOM").get() to prefs.aiModel("CUSTOM").get()) shouldBe
            ("http://10.10.1.14:1234/v1" to "qwen")
    }

    @Test
    fun `reset returns every setting it does not keep on purpose, one added later included`() {
        val settings = TranslationPreferences::class.java.methods
            .filter { it.parameterCount == 0 && Preference::class.java.isAssignableFrom(it.returnType) }
            .filter { it.name !in KEPT }
            .associate { it.name to it.invoke(prefs) as Preference<Any> }
        settings.values.forEach { it.set(changed(it.defaultValue())) }

        prefs.resetToDefaults()

        settings.filterValues { it.get() != it.defaultValue() }.keys.shouldBeEmpty()
    }

    @Test
    fun `reset keeps every setting it keeps on purpose, each named one a setting that exists`() {
        val kept = TranslationPreferences::class.java.methods
            .filter { it.parameterCount == 0 && Preference::class.java.isAssignableFrom(it.returnType) }
            .filter { it.name in KEPT }
            .associate { it.name to it.invoke(prefs) as Preference<Any> }
        kept.values.forEach { it.set(changed(it.defaultValue())) }

        prefs.resetToDefaults()

        (kept.keys to kept.filterValues { it.get() == it.defaultValue() }.keys) shouldBe (KEPT to emptySet())
    }

    private fun changed(value: Any): Any = when (value) {
        is Boolean -> !value
        is String -> value + "x"
        is Int -> value + 1
        is Long -> value + 1
        is Set<*> -> if (value.isEmpty()) setOf("x") else value.drop(1).toSet()
        is List<*> -> value.drop(1)
        else -> error("No changed value for ${value::class}")
    }

    private companion object {
        // The switch itself, app state, and an engine's setup the user typed in
        val KEPT = setOf(
            "enabled", "queuePaused", "queueRanAway", "characterOffersDismissed", "prompts",
            "pageAiPreset", "pageClaudeModel", "claudeModel", "aiPreset", "claudeApiKey",
            "deepLApiKey", "googleApiKey", "libreTranslateUrl", "libreTranslateApiKey",
            "customHttpUrl", "customHttpApiKey", "customHttpMethod", "customHttpHeaders", "customHttpTemplate",
            "customHttpPath", "customHttpCharges",
        )
    }
}
