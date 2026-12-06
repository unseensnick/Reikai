package reikai.presentation.translate

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.RestartAlt
import reikai.domain.translate.TranslationPreferences
import reikai.novel.translate.ChapterTranslationService
import reikai.novel.translate.engine.AiEngine
import reikai.novel.translate.engine.EngineSetting
import reikai.novel.translate.engine.Readiness
import reikai.novel.translate.engine.TranslationEngine
import reikai.novel.translate.engine.TranslationRequest
import reikai.novel.translate.engine.TranslationResult
import reikai.novel.translate.engine.TranslationResult.ErrorCode
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import java.util.Locale

/**
 * Settings -> Translation, ported from Tsundoku's `SettingsTranslationScreen` (tsundoku d73638cd0, Apache-2.0):
 * grouped by what each setting is for, the switch and language, the engine with its own settings and a test, what
 * is translated without asking, how requests are paced, and the translations kept.
 */
@Serializable
data object SettingsTranslationScreen : SearchableSettings {

    @Composable
    @ReadOnlyComposable
    override fun getTitleRes() = MR.strings.pref_category_translation

    @Composable
    override fun RowScope.AppBarAction() {
        val context = LocalContext.current
        val prefs = remember { context.appGraph.translationPreferences }
        var asking by remember { mutableStateOf(false) }
        IconButton(onClick = { asking = true }) {
            Icon(MaterialSymbols.Rounded.RestartAlt, contentDescription = stringResource(MR.strings.translation_reset))
        }
        if (asking) {
            AlertDialog(
                onDismissRequest = { asking = false },
                title = { Text(stringResource(MR.strings.translation_reset)) },
                text = { Text(stringResource(MR.strings.translation_reset_summary)) },
                confirmButton = {
                    TextButton(onClick = {
                        prefs.resetToDefaults()
                        asking = false
                    }) { Text(stringResource(MR.strings.action_reset)) }
                },
                dismissButton = {
                    TextButton(onClick = { asking = false }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
    }

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val prefs = remember { context.appGraph.translationPreferences }
        val engines = remember { context.appGraph.translationEngines }
        // Built off the main thread, since the first build loads the network stack
        val all = produceState(emptyList<TranslationEngine>()) { value = withIOContext { engines.offered() } }.value
        val engineId by prefs.engineId().collectAsState()
        val engine = all.firstOrNull { it.id == engineId }
        val navigator = LocalNavigator.current
        val deviceLanguage = deviceLanguageLabel()
        val languages = remember(deviceLanguage) { translationTargetLanguages(deviceLanguage).toMap() }
        val detect = stringResource(MR.strings.translation_detect)
        val sources = remember(detect) { translationSourceLanguages(detect).toMap() }
        val aiLabel = stringResource(MR.strings.translation_engine_ai)
        return listOf(
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_translation),
                preferenceItems = listOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = prefs.translateNovels(),
                        title = stringResource(MR.strings.pref_translate_novels),
                        subtitle = stringResource(MR.strings.pref_translate_novels_summary),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = prefs.targetLanguage(),
                        entries = languages,
                        title = stringResource(MR.strings.pref_translation_target_language),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = prefs.sourceLanguage(),
                        entries = sources,
                        title = stringResource(MR.strings.pref_translation_source_language),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = prefs.bilingual(),
                        title = stringResource(MR.strings.pref_translation_bilingual),
                        subtitle = stringResource(MR.strings.pref_translation_bilingual_summary),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_translation_engine),
                preferenceItems = listOf(
                    Preference.PreferenceItem.ListPreference(
                        preference = prefs.engineId(),
                        entries = all.associate { it.id to if (it is AiEngine) aiLabel else it.name },
                        title = stringResource(MR.strings.pref_translation_engine),
                        subtitle = if (engine == null) stringResource(MR.strings.translation_not_set) else "%s",
                    ),
                ) + engine?.let { engineItems(prefs, it) }.orEmpty() + listOf(
                    Preference.PreferenceItem.ListPreference(
                        preference = prefs.backupEngineId(),
                        entries = mapOf(TranslationPreferences.NO_ENGINE to stringResource(MR.strings.none)) +
                            all.filter { it.id != engineId }.associate {
                                it.id to
                                    if (it is AiEngine) aiLabel else it.name
                            },
                        title = stringResource(MR.strings.pref_translation_backup_engine),
                        subtitle = stringResource(MR.strings.pref_translation_backup_engine_summary),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_translation_automatic),
                preferenceItems = listOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = prefs.translateTitles(),
                        title = stringResource(MR.strings.pref_translate_titles),
                        subtitle = stringResource(MR.strings.pref_translate_titles_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = prefs.translateDownloads(),
                        title = stringResource(MR.strings.pref_translate_downloads),
                        subtitle = stringResource(MR.strings.pref_translate_downloads_summary),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_translation_requests),
                preferenceItems = listOf(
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
                    Preference.PreferenceItem.SliderPreference(
                        preference = prefs.parallelChapters(),
                        title = stringResource(MR.strings.pref_translation_parallel),
                        valueRange = 1..MAX_PARALLEL,
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        preference = prefs.requestTimeoutSeconds(),
                        title = stringResource(MR.strings.pref_translation_request_timeout),
                        valueText = { "$it s" },
                        valueRange = 30..300 step 30,
                        visible = engine?.isRateLimited == true,
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_translation_saved),
                preferenceItems = listOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(MR.strings.pref_translation_queue),
                        subtitle = queueSummary(),
                        onClick = { navigator.push(TranslationQueueRoute) },
                    ),
                    clearItem(),
                ),
            ),
        )
    }

    /** Lists the models [engine]'s server offers and sets [preference] to the one picked. */
    @Composable
    private fun modelPicker(
        engine: TranslationEngine,
        preference: tachiyomi.core.common.preference.Preference<String>,
    ): Preference.PreferenceItem<out Any, out Any> {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var listed by remember(engine.id) { mutableStateOf<List<String>?>(null) }
        var loading by remember(engine.id) { mutableStateOf(false) }
        listed?.let { models ->
            ModelListDialog(
                models = models,
                onPick = {
                    preference.set(it)
                    listed = null
                },
                onDismiss = { listed = null },
            )
        }
        return Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_translation_pick_model),
            subtitle = if (loading) stringResource(MR.strings.translation_models_loading) else null,
            onClick = {
                if (loading) return@TextPreference
                loading = true
                scope.launch {
                    listed = try {
                        withIOContext { engine.models() }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val reason = e.message ?: e.javaClass.simpleName
                        context.toast(context.stringResource(MR.strings.translation_models_failed, reason))
                        null
                    }
                    loading = false
                }
            },
        )
    }

    /** How many chapters wait to be translated, and whether the queue is paused. */
    @Composable
    private fun queueSummary(): String {
        val context = LocalContext.current
        val queue = remember { context.appGraph.translationQueue }
        // The queue reads its file only when first touched, so a queue saved before a restart counts here too
        LaunchedEffect(queue) { queue.restore() }
        val waiting by queue.queued.collectAsState()
        val paused by queue.paused.collectAsState()
        val count = waiting.size
        return when {
            count == 0 -> stringResource(MR.strings.translation_queue_none_waiting)
            paused -> pluralStringResource(MR.plurals.translation_queue_paused, count, count)
            else -> pluralStringResource(MR.plurals.translation_queue_waiting, count, count)
        }
    }

    /** Sends one sample sentence through [engine], to check an address, key and model before reading with them. */
    @Composable
    private fun testItem(
        prefs: TranslationPreferences,
        engine: TranslationEngine,
    ): Preference.PreferenceItem<out Any, out Any> {
        val scope = rememberCoroutineScope()
        var result by remember(engine.id) { mutableStateOf<String?>(null) }
        var running by remember(engine.id) { mutableStateOf(false) }
        val sample = stringResource(MR.strings.translation_test_sample)
        val testing = stringResource(MR.strings.translation_testing)
        val downloading = stringResource(MR.strings.translation_downloading)
        val unsupported = stringResource(MR.strings.translation_unsupported)
        val reasons = ErrorCode.entries.associateWith {
            stringResource(MR.strings.translation_test_failed, engineErrorText(it))
        }

        // What went wrong in plain words first, then the engine's own reason, so a refusal is never just a code
        fun failed(reason: String, detail: String) = "$reason\n$detail"
        return Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_translation_test),
            subtitle = result ?: stringResource(MR.strings.pref_translation_test_summary),
            // A slow engine takes a while on one sentence, so the row shows it is working until the answer lands
            widget = if (running) {
                { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) }
            } else {
                null
            },
            onClick = {
                if (running) return@TextPreference
                running = true
                result = testing
                scope.launchIO {
                    val to = prefs.targetOrDevice()
                    val answer = try {
                        when (engine.readiness("en", to)) {
                            Readiness.DOWNLOADING -> downloading
                            Readiness.UNSUPPORTED -> unsupported
                            Readiness.READY -> when (
                                val r = engine.translate(TranslationRequest(listOf(sample), "en", to))
                            ) {
                                is TranslationResult.Success -> r.texts.joinToString(" ")
                                is TranslationResult.Error -> failed(reasons.getValue(r.code), r.message)
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failed(reasons.getValue(ErrorCode.UNKNOWN), e.message ?: e.javaClass.simpleName)
                    }
                    withUIContext {
                        result = answer
                        running = false
                    }
                }
            },
        )
    }

    /** The picked engine's own settings, the prompts where it reads them, then a test. */
    @Composable
    internal fun engineItems(
        prefs: TranslationPreferences,
        engine: TranslationEngine,
    ): List<Preference.PreferenceItem<out Any, out Any>> {
        // An engine's settings can depend on one another, as the AI engine's on its provider
        val changed by produceState(0, prefs) { prefs.changes().collect { value++ } }
        val settings = remember(engine, changed) { engine.settings() }.flatMap { setting ->
            // Picked from the server's own list where the engine can ask for it, under the field it fills
            val picker = (setting as? EngineSetting.Model)?.takeIf { engine.listsModels }?.let {
                modelPicker(engine, it.preference)
            }
            listOfNotNull(setting.item(), picker)
        }
        val prompts = if (engine.takesPrompt) promptItems(prefs) else emptyList()
        return settings + prompts + testItem(prefs, engine)
    }

    @Composable
    private fun EngineSetting.item(): Preference.PreferenceItem<out Any, out Any> = when (this) {
        is EngineSetting.Choice -> Preference.PreferenceItem.ListPreference(
            preference = preference,
            entries = entries,
            title = stringResource(title),
        )
        is EngineSetting.Address -> {
            val address by preference.collectAsState()
            Preference.PreferenceItem.EditTextPreference(
                preference = preference,
                title = stringResource(MR.strings.pref_translation_server_address),
                subtitle = default?.let { address.ifBlank { defaultOf(it) }.escaped() },
            )
        }
        is EngineSetting.Key -> keyItem(preference)
        is EngineSetting.Model -> {
            val model by preference.collectAsState()
            Preference.PreferenceItem.EditTextPreference(
                preference = preference,
                title = stringResource(MR.strings.pref_translation_model),
                subtitle = model.ifBlank { defaultOf(default) }.escaped(),
            )
        }
        is EngineSetting.Text -> {
            val text by preference.collectAsState()
            Preference.PreferenceItem.EditTextPreference(
                preference = preference,
                title = stringResource(title),
                subtitle = when {
                    text.isBlank() -> stringResource(MR.strings.translation_not_set)
                    hidden -> stringResource(MR.strings.translation_set)
                    else -> text.escaped()
                },
            )
        }
        is EngineSetting.Switch -> Preference.PreferenceItem.SwitchPreference(
            preference = preference,
            title = stringResource(title),
        )
        is EngineSetting.Note -> Preference.PreferenceItem.InfoPreference(stringResource(text))
        EngineSetting.LanguageModels -> modelsItem()
    }

    @Composable
    private fun promptItems(prefs: TranslationPreferences): List<Preference.PreferenceItem<out Any, out Any>> {
        val prompts by prefs.prompts().collectAsState()
        val navigator = LocalNavigator.current
        return listOf(
            Preference.PreferenceItem.ListPreference(
                preference = prefs.promptId(),
                // A rewrite prompt is never the global one, so no global setting polishes every novel
                entries = prompts.filterNot { it.rewrite }.associate { it.id to it.name },
                title = stringResource(MR.strings.pref_translation_prompt),
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(MR.strings.pref_translation_prompts),
                subtitle = stringResource(MR.strings.pref_translation_prompts_summary),
                onClick = { navigator.push(PromptListRoute) },
            ),
            Preference.PreferenceItem.SliderPreference(
                preference = prefs.contextParagraphs(),
                title = stringResource(MR.strings.pref_translation_context),
                valueRange = 0..ChapterTranslationService.MAX_CONTEXT,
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

    /** The language models on the device, each deletable; a deleted one is fetched again when a chapter needs it. */
    @Composable
    private fun modelsItem(): Preference.PreferenceItem<out Any, out Any> {
        val context = LocalContext.current
        val graph = remember { context.appGraph }
        var managing by rememberSaveable { mutableStateOf(false) }
        // Read again after each delete, since ML Kit reports no change
        var generation by remember { mutableIntStateOf(0) }
        val models by produceState<List<String>?>(null, generation) {
            value = graph.mlKitTranslator.downloaded().sortedBy { Locale.forLanguageTag(it).displayLanguage }
        }
        if (managing) {
            LanguageModelsDialog(
                models = models.orEmpty(),
                onDelete = { language ->
                    graph.appCoroutineScope.launch {
                        graph.mlKitTranslator.delete(language)
                        withUIContext { generation++ }
                    }
                },
                onDismiss = { managing = false },
            )
        }
        return Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_translation_models),
            subtitle = models?.let { pluralStringResource(MR.plurals.translation_models_downloaded, it.size, it.size) },
            onClick = { managing = true },
        )
    }

    @Composable
    private fun clearItem(): Preference.PreferenceItem<out Any, out Any> {
        val context = LocalContext.current
        val graph = remember { context.appGraph }
        var confirming by rememberSaveable { mutableStateOf(false) }
        val cleared = stringResource(MR.strings.translations_cleared)
        val clearedPartly = stringResource(MR.strings.translations_cleared_partly)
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
                                val whole = graph.translationStorage.clear()
                                withUIContext { context.toast(if (whole) cleared else clearedPartly) }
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

    // More than a few at once only queues requests behind the engine's spacing
    private const val MAX_PARALLEL = 4

    // The subtitle is a format string, so a literal % in a value would break it
    private fun String.escaped() = replace("%", "%%")
}

/** The models a server lists, one tap picking one. */
@Composable
private fun ModelListDialog(models: List<String>, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.pref_translation_model)) },
        text = {
            if (models.isEmpty()) {
                Text(stringResource(MR.strings.translation_models_none_listed))
            } else {
                LazyColumn {
                    items(models) { model ->
                        Text(
                            model,
                            modifier = Modifier.fillMaxWidth().clickable { onPick(model) }.padding(vertical = 12.dp),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

/** The language models on the device; English is built in and has no delete. */
@Composable
private fun LanguageModelsDialog(models: List<String>, onDelete: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.pref_translation_models)) },
        text = {
            Column {
                if (models.isEmpty()) Text(stringResource(MR.strings.translation_models_none))
                models.forEach { language ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            Locale.forLanguageTag(language).displayLanguage.ifBlank { language },
                            modifier = Modifier.weight(1f),
                        )
                        if (language != ENGLISH) {
                            IconButton(onClick = { onDelete(language) }) {
                                Icon(
                                    MaterialSymbols.Rounded.Delete,
                                    contentDescription = stringResource(MR.strings.action_delete),
                                )
                            }
                        }
                    }
                }
                Text(
                    stringResource(MR.strings.translation_models_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_close)) } },
    )
}

// ML Kit's built-in model, which it cannot delete
private const val ENGLISH = "en"
