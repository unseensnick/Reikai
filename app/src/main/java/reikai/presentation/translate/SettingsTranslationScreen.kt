package reikai.presentation.translate

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import reikai.domain.translate.TranslationPreferences
import reikai.novel.translate.engine.AiEngine
import reikai.novel.translate.engine.AiPreset
import reikai.novel.translate.engine.DeepLEngine
import reikai.novel.translate.engine.GoogleCloudEngine
import reikai.novel.translate.engine.LibreTranslateEngine
import reikai.novel.translate.engine.Readiness
import reikai.novel.translate.engine.TranslationEngine
import reikai.novel.translate.engine.TranslationRequest
import reikai.novel.translate.engine.TranslationResult
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import java.util.Locale

/**
 * Settings -> Reader -> Novels -> Translation, ported from Tsundoku's `SettingsTranslationScreen` (tsundoku
 * d73638cd0, Apache-2.0): the global switch, the engine, the language, pacing and Clear translations, then the
 * picked engine's own settings and a test.
 */
@Serializable
data object SettingsTranslationScreen : SearchableSettings {

    @Composable
    @ReadOnlyComposable
    override fun getTitleRes() = MR.strings.pref_category_translation

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val prefs = remember { context.appGraph.translationPreferences }
        val engines = remember { context.appGraph.translationEngines }
        val engineId by prefs.engineId().collectAsState()
        val engine = engines.all.firstOrNull { it.id == engineId }
        return listOfNotNull(
            generalGroup(prefs, engines.all, engine),
            engine?.let { engineGroup(prefs, it) },
        )
    }

    @Composable
    private fun generalGroup(
        prefs: TranslationPreferences,
        engines: List<TranslationEngine>,
        engine: TranslationEngine?,
    ): Preference.PreferenceGroup {
        val aiLabel = stringResource(MR.strings.translation_engine_ai)
        val deviceLanguage = stringResource(
            MR.strings.translation_device_language,
            Locale.getDefault().displayLanguage,
        )
        val languages = remember(deviceLanguage) {
            // The two-letter languages, which the engines take; the three-letter rest no engine translates
            mapOf("" to deviceLanguage) + Locale.getISOLanguages()
                .filter { it.length == 2 }
                .map { it to Locale.forLanguageTag(it).displayLanguage }
                .filter { (code, name) -> name.isNotBlank() && name != code }
                .sortedBy { it.second.lowercase() }
        }
        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.pref_category_translation),
            preferenceItems = listOfNotNull(
                Preference.PreferenceItem.SwitchPreference(
                    preference = prefs.translateNovels(),
                    title = stringResource(MR.strings.pref_translate_novels),
                    subtitle = stringResource(MR.strings.pref_translate_novels_summary),
                ),
                Preference.PreferenceItem.ListPreference(
                    preference = prefs.engineId(),
                    entries = engines.associate { it.id to if (it is AiEngine) aiLabel else it.name },
                    title = stringResource(MR.strings.pref_translation_engine),
                    subtitle = if (engine == null) stringResource(MR.strings.translation_not_set) else "%s",
                ),
                Preference.PreferenceItem.ListPreference(
                    preference = prefs.targetLanguage(),
                    entries = languages,
                    title = stringResource(MR.strings.pref_translation_target_language),
                ),
                Preference.PreferenceItem.SliderPreference(
                    preference = prefs.chunkSize(),
                    title = stringResource(MR.strings.pref_translation_chunk_size),
                    valueRange = 5..100 step 5,
                ),
                Preference.PreferenceItem.SliderPreference(
                    preference = prefs.requestDelayMs(),
                    title = stringResource(MR.strings.pref_translation_request_delay),
                    valueText = { "$it ms" },
                    valueRange = 0..5_000 step 250,
                    // Only a network engine is paced
                    visible = engine?.isRateLimited == true,
                ),
                clearItem(),
            ),
        )
    }

    /** Sends one sample sentence through [engine], to check an address, key and model before reading with them. */
    @Composable
    private fun testItem(
        prefs: TranslationPreferences,
        engine: TranslationEngine,
    ): Preference.PreferenceItem<out Any, out Any> {
        val scope = rememberCoroutineScope()
        var result by remember(engine.id) { mutableStateOf<String?>(null) }
        val sample = stringResource(MR.strings.translation_test_sample)
        val testing = stringResource(MR.strings.translation_testing)
        val downloading = stringResource(MR.strings.translation_downloading)
        val unsupported = stringResource(MR.strings.translation_unsupported)
        return Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_translation_test),
            subtitle = result ?: stringResource(MR.strings.pref_translation_test_summary),
            onClick = {
                if (result == testing) return@TextPreference
                result = testing
                scope.launchIO {
                    val to = prefs.targetLanguage().get().ifBlank { Locale.getDefault().language }
                    val answer = try {
                        when (engine.readiness("en", to)) {
                            Readiness.DOWNLOADING -> downloading
                            Readiness.UNSUPPORTED -> unsupported
                            Readiness.READY -> when (
                                val r = engine.translate(TranslationRequest(listOf(sample), "en", to))
                            ) {
                                is TranslationResult.Success -> r.texts.joinToString(" ")
                                is TranslationResult.Error -> r.message
                            }
                        }
                    } catch (e: Exception) {
                        e.message ?: e.javaClass.simpleName
                    }
                    withUIContext { result = answer }
                }
            },
        )
    }

    @Composable
    private fun engineGroup(prefs: TranslationPreferences, engine: TranslationEngine): Preference.PreferenceGroup {
        val settings = when (engine.id) {
            AiEngine.ID -> aiItems(prefs)
            DeepLEngine.ID -> listOf(keyItem(prefs.deepLApiKey()))
            GoogleCloudEngine.ID -> listOf(keyItem(prefs.googleApiKey()))
            LibreTranslateEngine.ID -> listOf(
                Preference.PreferenceItem.EditTextPreference(
                    preference = prefs.libreTranslateUrl(),
                    title = stringResource(MR.strings.pref_translation_server_address),
                ),
                keyItem(prefs.libreTranslateApiKey()),
            )
            else -> mlKitItems(prefs)
        }
        val title = if (engine is AiEngine) stringResource(MR.strings.translation_engine_ai) else engine.name
        return Preference.PreferenceGroup(title = title, preferenceItems = settings + testItem(prefs, engine))
    }

    @Composable
    private fun aiItems(prefs: TranslationPreferences): List<Preference.PreferenceItem<out Any, out Any>> {
        val presetName by prefs.aiPreset().collectAsState()
        val preset = AiPreset.entries.firstOrNull { it.name == presetName } ?: AiPreset.OPENAI
        val baseUrl by prefs.aiBaseUrl().collectAsState()
        val model by prefs.aiModel().collectAsState()
        return listOfNotNull(
            Preference.PreferenceItem.ListPreference(
                preference = prefs.aiPreset(),
                entries = AiPreset.entries.associate { it.name to it.label },
                title = stringResource(MR.strings.pref_translation_ai_provider),
            ),
            Preference.PreferenceItem.EditTextPreference(
                preference = prefs.aiBaseUrl(),
                title = stringResource(MR.strings.pref_translation_server_address),
                subtitle = baseUrl.ifBlank { defaultOf(preset.baseUrl) }.escaped(),
            ),
            keyItem(prefs.aiApiKey()).takeIf { preset.needsKey || preset == AiPreset.CUSTOM },
            Preference.PreferenceItem.EditTextPreference(
                preference = prefs.aiModel(),
                title = stringResource(MR.strings.pref_translation_model),
                subtitle = model.ifBlank { defaultOf(preset.model) }.escaped(),
            ),
        )
    }

    @Composable
    private fun defaultOf(value: String): String =
        if (value.isBlank()) {
            stringResource(MR.strings.translation_not_set)
        } else {
            stringResource(MR.strings.translation_provider_default, value)
        }

    /** A key is shown by its last four characters only, as the screen may be on show. */
    @Composable
    private fun keyItem(
        preference: tachiyomi.core.common.preference.Preference<String>,
    ): Preference.PreferenceItem<out Any, out Any> {
        val key by preference.collectAsState()
        return Preference.PreferenceItem.EditTextPreference(
            preference = preference,
            title = stringResource(MR.strings.pref_translation_api_key),
            subtitle = if (key.isBlank()) {
                stringResource(MR.strings.translation_not_set)
            } else {
                "••••" + key.takeLast(4).escaped()
            },
        )
    }

    @Composable
    private fun mlKitItems(prefs: TranslationPreferences): List<Preference.PreferenceItem<out Any, out Any>> = listOf(
        Preference.PreferenceItem.SwitchPreference(
            preference = prefs.mlKitWifiOnly(),
            title = stringResource(MR.strings.pref_translation_mlkit_wifi_only),
        ),
        Preference.PreferenceItem.InfoPreference(stringResource(MR.strings.pref_translation_mlkit_note)),
    )

    @Composable
    private fun clearItem(): Preference.PreferenceItem<out Any, out Any> {
        val context = LocalContext.current
        val graph = remember { context.appGraph }
        var confirming by rememberSaveable { mutableStateOf(false) }
        val cleared = stringResource(MR.strings.translations_cleared)
        if (confirming) {
            val dismiss = { confirming = false }
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text(stringResource(MR.strings.pref_clear_translations)) },
                text = { Text(stringResource(MR.strings.clear_translations_confirm)) },
                dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(MR.strings.action_cancel)) } },
                confirmButton = {
                    TextButton(
                        onClick = {
                            dismiss()
                            graph.appCoroutineScope.launch {
                                graph.translationCache.clear()
                                graph.translationFiles.clearAll()
                                withUIContext { context.toast(cleared) }
                            }
                        },
                    ) { Text(stringResource(MR.strings.action_ok)) }
                },
            )
        }
        return Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_clear_translations),
            subtitle = stringResource(MR.strings.pref_clear_translations_summary),
            onClick = { confirming = true },
        )
    }

    // The subtitle is a format string, so a literal % in a value would break it
    private fun String.escaped() = replace("%", "%%")
}
