package reikai.presentation.translate

import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.key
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
import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metrox.viewmodel.metroViewModel
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.LocalSettingsIndexing
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.presentation.more.settings.screen.showsContent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import mihon.app.di.appGraph
import mihon.core.navigation.LocalNavigator
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Delete
import mihon.icons.materialsymbols.rounded.RestartAlt
import reikai.domain.library.ContentType
import reikai.domain.translate.PromptStyle
import reikai.domain.translate.TranslationPreferences
import reikai.novel.font.NovelFont
import reikai.presentation.reader.builtInReaderFonts
import reikai.translate.SpendGate
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationPlanning.PageReaderSetup
import reikai.translate.engine.AiEngine
import reikai.translate.engine.EngineRole
import reikai.translate.engine.EngineSetting
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Readiness
import reikai.translate.engine.ReadsImages
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationFailure
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import reikai.translate.engine.TranslationResult.ErrorCode
import reikai.translate.page.ImageCheck
import reikai.translate.page.RegionKind
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.lang.withUIContext
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

/**
 * Settings -> Translation, ported from Tsundoku's `SettingsTranslationScreen` (tsundoku d73638cd0, Apache-2.0): the
 * switch for translation as a whole, then, while it is on, grouped by what each setting is for: the basics, the
 * engine with its own settings and a test, what is translated without asking, the translations kept, and how
 * requests are paced last, for those who tune them.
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
        val isOn by prefs.enabled().collectAsState()
        val master = Preference.PreferenceItem.SwitchPreference(
            preference = prefs.enabled(),
            title = stringResource(MR.strings.pref_translation_enabled),
            subtitle = stringResource(MR.strings.pref_translation_enabled_summary),
        )
        val navigator = LocalNavigator.current
        val about = Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.about_translation),
            subtitle = stringResource(MR.strings.about_translation_summary),
            onClick = { navigator.push(AboutTranslationRoute) },
        )
        // Settings search composes every screen to index it: there the rows come from defaults, so it lists no engines
        // and restores no queue, which would start translating
        val model = if (LocalSettingsIndexing.current) null else metroViewModel<SettingsTranslationModel>()
        // Off: the switch alone, and no engine is built. About stays, so it can be read before turning it on
        return if (isOn) listOf(master) + translationGroups(prefs, model) + about else listOf(master, about)
    }

    @Composable
    private fun translationGroups(prefs: TranslationPreferences, model: SettingsTranslationModel?): List<Preference> {
        val context = LocalContext.current
        val pageModels = remember { context.appGraph.pageModels }
        val all = model?.offered?.collectAsState()?.value.orEmpty()
        val engineId by prefs.engineId().collectAsState()
        val engine = all.firstOrNull { it.id == engineId }
        val navigator = LocalNavigator.current
        val deviceLanguage = deviceLanguageLabel()
        val languages = remember(deviceLanguage) { translationTargetLanguages(deviceLanguage).toMap() }
        val detect = stringResource(MR.strings.translation_detect)
        val sources = remember(detect) { translationSourceLanguages(detect).toMap() }
        val aiLabel = stringResource(MR.strings.translation_engine_ai)
        // Settings for one content type, gone while Show leaves that type out
        val novels = showsContent(ContentType.NOVELS)
        val manga = showsContent(ContentType.MANGA)
        val facts = model?.facts?.collectAsState()?.value ?: TranslationSetupFacts()
        val shown = translationRowsShown(novels, manga, facts)
        // Nothing automatic spends: with an engine that charges, these wait for a tap on each chapter
        val freeOnly = stringResource(MR.strings.translation_free_engines_only)
        val titlesNote = freeOnly.takeIf { shown.titlesNote }
        val downloadsNote = freeOnly.takeIf { shown.downloadsNote }
        return listOf(
            // The engine first: the switches below need one, and with none they do nothing
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_translation_engine),
                preferenceItems = listOf(
                    Preference.PreferenceItem.ListPreference(
                        preference = prefs.engineId(),
                        entries = all.associate { it.id to engineLabel(it, aiLabel) },
                        title = stringResource(MR.strings.pref_translation_engine),
                        subtitle = if (engine == null) stringResource(MR.strings.translation_not_set) else "%s",
                    ),
                ) + engine?.let { picked -> model?.let { engineItems(prefs, picked, it) } }.orEmpty() + listOf(
                    Preference.PreferenceItem.ListPreference(
                        preference = prefs.backupEngineId(),
                        entries = mapOf(TranslationPreferences.NO_ENGINE to stringResource(MR.strings.none)) +
                            all.filter { it.id != engineId }.associate { it.id to engineLabel(it, aiLabel) },
                        title = stringResource(MR.strings.pref_translation_backup_engine),
                        subtitle = stringResource(MR.strings.pref_translation_backup_engine_summary),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_translation_basics),
                preferenceItems = listOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = prefs.translateNovels(),
                        title = stringResource(MR.strings.pref_translate_novels),
                        subtitle = stringResource(MR.strings.pref_translate_novels_summary),
                        visible = novels,
                    ),
                    mangaPagesItem(prefs, visible = manga),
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
                        visible = novels,
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_manga_pages),
                visible = shown.pageGroup,
                preferenceItems = pageReaderItems(prefs, facts.pageReader, aiLabel, model) +
                    fontItems(prefs) +
                    pageKindsItem(prefs) +
                    detectionItems(prefs),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_translation_automatic),
                preferenceItems = listOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = prefs.translateTitles(),
                        title = stringResource(MR.strings.pref_translate_titles),
                        subtitle = titlesNote ?: stringResource(MR.strings.pref_translate_titles_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = prefs.translateChapterNames(),
                        title = stringResource(MR.strings.pref_translate_chapter_names),
                        subtitle = stringResource(MR.strings.pref_translate_chapter_names_summary),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = prefs.translateDownloads(),
                        title = stringResource(MR.strings.pref_translate_downloads),
                        subtitle = downloadsNote ?: stringResource(MR.strings.pref_translate_downloads_summary),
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
                    pageModelsItem(visible = manga),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = remember { context.appGraph.taskBannerPreferences }.showTranslating,
                        title = stringResource(MR.strings.pref_show_translating_banner),
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(MR.strings.pref_category_advanced),
                preferenceItems = listOf(
                    Preference.PreferenceItem.ListPreference(
                        preference = prefs.pageBubbles(),
                        entries = mapOf(
                            TranslationPreferences.BUBBLES_AUTO to stringResource(MR.strings.page_bubbles_auto),
                            TranslationPreferences.BUBBLES_MODEL to stringResource(MR.strings.page_bubbles_model),
                            TranslationPreferences.BUBBLES_PHONE to stringResource(MR.strings.page_reader_phone_short),
                        ),
                        title = stringResource(MR.strings.pref_page_bubbles),
                        visible = shown.pageBubbles,
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = prefs.modelsWifiOnly(),
                        title = stringResource(MR.strings.pref_translation_models_wifi_only),
                        onValueChanged = {
                            pageModels.wifiOnlyChanged(it)
                            true
                        },
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        preference = prefs.chunkSize(),
                        title = stringResource(MR.strings.pref_translation_chunk_size),
                        valueRange = 5..100 step 5,
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        preference = prefs.requestDelayMs(),
                        title = stringResource(MR.strings.pref_translation_request_delay),
                        valueText = { stringResource(MR.strings.translation_milliseconds, it) },
                        valueRange = 0..5_000 step 250,
                        // Only a network engine is paced, in whichever role it reads or translates
                        visible = shown.paced,
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        preference = prefs.askAboveChapters(),
                        title = stringResource(MR.strings.pref_translation_ask_above),
                        valueText = { if (it == 0) stringResource(MR.strings.off) else it.toString() },
                        valueRange = 0..50 step 5,
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        preference = prefs.parallelChapters(),
                        title = stringResource(MR.strings.pref_translation_parallel),
                        valueRange = 1..MAX_PARALLEL,
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        preference = prefs.requestTimeoutSeconds(),
                        title = stringResource(MR.strings.pref_translation_request_timeout),
                        valueText = { stringResource(MR.strings.seconds_short, it) },
                        valueRange = 30..300 step 30,
                        visible = shown.paced,
                    ),
                ),
            ),
        )
    }

    /** The model row: one tap opens the server's list, where a model is picked, searched for or typed. */
    @Composable
    private fun modelPicker(
        engine: TranslationEngine,
        setting: EngineSetting.Model,
        screenModel: SettingsTranslationModel?,
    ): Preference.PreferenceItem<out Any, out Any> {
        val model by setting.preference.collectAsState()
        // Held by the model, so the open picker and its answer outlive a rotation; none while settings search indexes,
        // which only reads the row
        val listing = screenModel?.models?.collectAsState()?.value
        val open = listing as? ModelListing.Open
        if (screenModel != null && open?.key == setting.preference.key()) {
            ModelPickerDialog(
                models = (open as? ModelListing.Listed)?.models,
                // What went wrong in plain words first, then the server's own reason, as Test engine says it
                error = (open as? ModelListing.Failed)?.let {
                    stringResource(MR.strings.translation_models_failed, engineErrorText(it.code)) + "\n" + it.message
                },
                current = model.ifBlank { setting.default },
                recommended = setting.recommended,
                onPick = {
                    setting.preference.set(it)
                    screenModel.closeModels()
                },
                onDismiss = screenModel::closeModels,
            )
        }
        return Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_translation_model),
            // Shown as written: a text row never formats its subtitle, unlike an edit row
            subtitle = model.ifBlank { defaultOf(setting.default) },
            onClick = { screenModel?.listModels(engine, setting.preference.key()) },
        )
    }

    /** How many chapters wait to be translated, and whether the queue is paused. */
    @Composable
    private fun queueSummary(): String {
        val context = LocalContext.current
        // The model restores the saved queue; this reads only what is in memory
        val queue = remember { context.appGraph.translationQueue }
        val waiting by queue.queued.collectAsState()
        val paused by queue.paused.collectAsState()
        val failed by queue.failed.collectAsState()
        val count = waiting.size
        return when {
            // Failed chapters stay listed on the queue screen, so they are what it holds once nothing waits
            count == 0 && failed.isNotEmpty() ->
                pluralStringResource(MR.plurals.translation_queue_failed, failed.size, failed.size)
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
        watched: List<tachiyomi.core.common.preference.Preference<String>>,
    ): Preference.PreferenceItem<out Any, out Any> {
        val context = LocalContext.current
        val sample = stringResource(MR.strings.translation_test_sample)
        val downloading = stringResource(MR.strings.translation_downloading)
        val modelFailed = stringResource(MR.strings.translation_model_failed)
        val unsupported = stringResource(MR.strings.translation_unsupported)
        val reasons = failureReasons()
        return engineCheckItem(
            engine,
            watched,
            title = stringResource(MR.strings.pref_translation_test),
            summary = stringResource(MR.strings.pref_translation_test_summary),
            testing = stringResource(MR.strings.translation_testing),
        ) {
            val to = prefs.targetOrDevice()
            // A tap is an ask, so a language model whose download failed is fetched again; read here, not in
            // composition, so drawing the row needs no graph
            context.appGraph.translationEngines.retryModels()
            when (engine.readiness("en", to)) {
                Readiness.DOWNLOADING -> downloading
                Readiness.FAILED -> modelFailed
                Readiness.UNSUPPORTED -> unsupported
                // A tap's test of the engine itself: one sample, nothing looked up or kept
                Readiness.READY -> when (
                    val r = withContext(TESTED) {
                        context.appGraph.paidRequests.translate(engine, TranslationRequest(listOf(sample), "en", to))
                    }
                ) {
                    is TranslationResult.Success -> r.texts.singleOrNull() ?: reasons.getValue(ErrorCode.BAD_ANSWER)
                    is TranslationResult.Error -> "${reasons.getValue(r.code)}\n${r.message}"
                    // One sample sent once, so it lands whole or not at all
                    is TranslationResult.Partial ->
                        "${reasons.getValue(r.error?.code ?: ErrorCode.UNKNOWN)}\n${r.error?.message.orEmpty()}"
                }
            }
        }
    }

    /**
     * A row that checks [engine] on a tap, and by itself once [watched] changes while the engine charges nothing, since
     * nothing automatic spends on one: [check] answers the row's line, a failure shown as its reason, then the
     * engine's own words, so a refusal is never just a code. One rule for every engine test on the screen.
     */
    @Composable
    private fun engineCheckItem(
        engine: TranslationEngine,
        watched: List<tachiyomi.core.common.preference.Preference<String>>,
        title: String,
        summary: String,
        testing: String,
        check: suspend () -> String,
    ): Preference.PreferenceItem<out Any, out Any> {
        val scope = rememberCoroutineScope()
        var result by remember(engine.id) { mutableStateOf<String?>(null) }
        var running by remember(engine.id) { mutableStateOf(false) }
        val reasons = failureReasons()

        fun test() {
            if (running) return
            running = true
            result = testing
            scope.launchIO {
                val answer = try {
                    check()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: TranslationFailure) {
                    "${reasons.getValue(e.code)}\n${e.message}"
                } catch (e: Exception) {
                    "${reasons.getValue(ErrorCode.UNKNOWN)}\n${e.message ?: e.javaClass.simpleName}"
                }
                withUIContext {
                    result = answer
                    running = false
                }
            }
        }

        // A new key or model is tried at once, so a wrong one shows here rather than on the first chapter or page
        val values = watched.map { key(it.key()) { it.collectAsState().value } }
        var seen by remember(engine.id) { mutableStateOf(values) }
        LaunchedEffect(values) {
            if (values != seen) {
                seen = values
                if (engine.isConfigured() && !engine.chargesPerUse) test()
            }
        }
        return Preference.PreferenceItem.TextPreference(
            title = title,
            subtitle = result ?: summary,
            // A slow engine takes a while on one question, so the row shows it is working until the answer lands
            widget = if (running) {
                { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp) }
            } else {
                null
            },
            onClick = { test() },
        )
    }

    @Composable
    private fun failureReasons(): Map<ErrorCode, String> =
        ErrorCode.entries.associateWith { stringResource(MR.strings.translation_test_failed, engineErrorText(it)) }

    /** The picked engine's own settings, the prompts where it reads them, then a test. */
    @Composable
    internal fun engineItems(
        prefs: TranslationPreferences,
        engine: TranslationEngine,
        screenModel: SettingsTranslationModel,
    ): List<Preference.PreferenceItem<out Any, out Any>> {
        val (settings, watched) = settingItems(prefs, engine, screenModel)
        val prompts = if (engine.takesPrompt) promptItems(prefs) else emptyList()
        return settings + batchItems(prefs, engine) + prompts + testItem(prefs, engine, watched)
    }

    /** [engine]'s own paragraphs per request and earlier paragraphs, at Default until set, over the global ones. */
    @Composable
    private fun batchItems(
        prefs: TranslationPreferences,
        engine: TranslationEngine,
    ): List<Preference.PreferenceItem<out Any, out Any>> {
        // Default names the global count it follows, set in its own row
        val default = stringResource(MR.strings.label_default)
        val globalChunk by prefs.chunkSize().collectAsState()
        val globalContext by prefs.contextParagraphs().collectAsState()
        val chunk = remember(engine.id) { prefs.engineChunkSize(engine.id) }
        val context = remember(engine.id) { prefs.engineContext(engine.id) }
        return listOfNotNull(
            Preference.PreferenceItem.SliderPreference(
                preference = chunk,
                title = stringResource(MR.strings.pref_translation_engine_chunk),
                valueText = { if (it == 0) "$default ($globalChunk)" else it.toString() },
                valueRange = 0..100 step 5,
            ),
            // Only a prompt carries the paragraphs before
            Preference.PreferenceItem.SliderPreference(
                preference = context,
                title = stringResource(MR.strings.pref_translation_engine_context),
                valueText = { if (it < 0) "$default ($globalContext)" else it.toString() },
                valueRange = -1..TranslationPlanning.MAX_CONTEXT,
            ).takeIf { engine.takesPrompt },
        )
    }

    /** [engine]'s own settings, and the key and model ones, whose change is tested at once. */
    @Composable
    private fun settingItems(
        prefs: TranslationPreferences,
        engine: TranslationEngine,
        screenModel: SettingsTranslationModel?,
    ): Pair<
        List<Preference.PreferenceItem<out Any, out Any>>,
        List<tachiyomi.core.common.preference.Preference<String>>,
        > {
        // An engine's settings can depend on one another, as the AI engine's on its provider
        val changed by produceState(0, prefs) { prefs.changes().collect { value++ } }
        val all = remember(engine, changed) { engine.settings() }
        val settings = all.map { setting ->
            // Picked from the server's own list where the engine can ask for it, else typed
            if (setting is EngineSetting.Model && engine.listsModels) {
                modelPicker(engine, setting, screenModel)
            } else {
                setting.item()
            }
        }
        val watched = all.mapNotNull {
            when (it) {
                is EngineSetting.Key -> it.preference
                is EngineSetting.Model -> it.preference
                else -> null
            }
        }
        return settings to watched
    }

    @Composable
    private fun EngineSetting.item(): Preference.PreferenceItem<out Any, out Any> = when (this) {
        is EngineSetting.Choice -> Preference.PreferenceItem.ListPreference(
            preference = preference,
            entries = entries,
            title = stringResource(title),
        )
        is EngineSetting.Options -> Preference.PreferenceItem.ListPreference(
            preference = preference,
            entries = entries.mapValues { (_, label) -> stringResource(label) },
            title = stringResource(title),
        )
        is EngineSetting.Address -> {
            val address by preference.collectAsState()
            Preference.PreferenceItem.EditTextPreference(
                preference = preference,
                title = stringResource(MR.strings.pref_translation_server_address),
                subtitle = default?.let { address.ifBlank { defaultOf(it) }.escaped() },
                canClear = true,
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
                isSecret = hidden,
                canClear = true,
            )
        }
        is EngineSetting.Charges -> {
            // Read again as the screen redraws on any setting written, a key typed included; while the rule finds a
            // credential it charges whatever the switch says, so no switch is offered
            if (finds()) {
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_charges),
                    subtitle = stringResource(MR.strings.pref_translation_charges_found),
                )
            } else {
                Preference.PreferenceItem.SwitchPreference(
                    preference = preference,
                    title = stringResource(MR.strings.pref_translation_charges),
                    subtitle = stringResource(MR.strings.pref_translation_charges_summary),
                )
            }
        }
        is EngineSetting.Note -> Preference.PreferenceItem.InfoPreference(stringResource(text))
        EngineSetting.LanguageModels -> modelsItem()
    }

    @Composable
    private fun promptItems(prefs: TranslationPreferences): List<Preference.PreferenceItem<out Any, out Any>> {
        val prompts by prefs.prompts().collectAsState()
        val target by prefs.targetLanguage().collectAsState()
        val navigator = LocalNavigator.current
        val off = stringResource(MR.strings.off)
        return listOf(
            Preference.PreferenceItem.ListPreference(
                preference = prefs.promptId(),
                // A rewrite prompt only ever rewrites, through Improve below
                entries = prompts.filterNot { it.rewrite }.associate { it.id to it.name },
                title = stringResource(MR.strings.pref_translation_prompt),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = prefs.promptTone(),
                entries = mapOf(
                    PromptStyle.NEUTRAL to stringResource(MR.strings.translation_style_default),
                    "formal" to stringResource(MR.strings.translation_tone_formal),
                    "casual" to stringResource(MR.strings.translation_tone_casual),
                    "humorous" to stringResource(MR.strings.translation_tone_humorous),
                ),
                title = stringResource(MR.strings.pref_translation_tone),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = prefs.promptContent(),
                entries = mapOf(
                    PromptStyle.GENERAL to stringResource(MR.strings.translation_style_default),
                    "literary" to stringResource(MR.strings.translation_content_literary),
                    "conversational" to stringResource(MR.strings.translation_content_conversational),
                    "poetic" to stringResource(MR.strings.translation_content_poetic),
                ),
                title = stringResource(MR.strings.pref_translation_content),
            ),
            Preference.PreferenceItem.SwitchPreference(
                preference = prefs.promptPreserveStyle(),
                title = stringResource(MR.strings.pref_translation_preserve_style),
                subtitle = stringResource(MR.strings.pref_translation_preserve_style_summary),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = prefs.improveEnglish(),
                entries = mapOf("" to off) + prompts.filter { it.rewrite }.associate { it.id to it.name },
                title = stringResource(MR.strings.improve_language, readingLanguageName(target)),
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(MR.strings.pref_translation_prompts),
                subtitle = stringResource(MR.strings.pref_translation_prompts_summary),
                onClick = { navigator.push(PromptListRoute) },
            ),
            Preference.PreferenceItem.SliderPreference(
                preference = prefs.contextParagraphs(),
                title = stringResource(MR.strings.pref_translation_context),
                valueRange = 0..TranslationPlanning.MAX_CONTEXT,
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
            isSecret = true,
            canClear = true,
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
            value = graph.mlKitTranslator.downloaded().sortedBy(::languageName)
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

    /**
     * Translate manga pages, which asks before its first download: the page models (about 390 MB) are fetched only
     * once the user agrees, and the switch turns on with that answer.
     */
    @Composable
    internal fun mangaPagesItem(
        prefs: TranslationPreferences,
        visible: Boolean,
    ): Preference.PreferenceItem<out Any, out Any> {
        val context = LocalContext.current
        val pageModels = remember { context.appGraph.pageModels }
        val ask = rememberPageModelsAsk {
            pageModels.download()
            prefs.translateMangaPages().set(true)
        }
        return Preference.PreferenceItem.SwitchPreference(
            preference = prefs.translateMangaPages(),
            title = stringResource(MR.strings.pref_translate_manga_pages),
            subtitle = stringResource(MR.strings.pref_translate_manga_pages_summary),
            visible = visible,
            // Asked first while models are missing: the switch turns on with the answer
            onValueChanged = { on -> !on || ask(pageModels::missingBytes) },
        )
    }

    /**
     * What reads manga pages, an engine of its own's settings where one is picked, and a check that the engine
     * reading them sees images. Back to the phone with manga-ocr missing asks first, as the switch does.
     * [reader], the answer the plan reads too, decides which rows show.
     */
    @Composable
    internal fun pageReaderItems(
        prefs: TranslationPreferences,
        reader: PageReaderSetup,
        aiLabel: String,
        screenModel: SettingsTranslationModel?,
    ): List<Preference.PreferenceItem<out Any, out Any>> {
        val context = LocalContext.current
        val graph = remember { context.appGraph }
        // Built off the main thread, since the first build loads the network stack
        val readers = produceState(emptyMap<String, TranslationEngine>()) {
            value = withIOContext { graph.translationEngines.pageReaders }
        }.value
        val choice by prefs.pageReader().collectAsState()
        val ask = rememberPageModelsAsk {
            prefs.pageReader().set(TranslationPreferences.PAGE_READER_PHONE)
            graph.pageModels.downloadChanged()
        }
        val readWith = Preference.PreferenceItem.ListPreference(
            preference = prefs.pageReader(),
            entries = mapOf(
                TranslationPreferences.PAGE_READER_PHONE to stringResource(MR.strings.page_reader_phone),
                TranslationPreferences.PAGE_READER_SAME to stringResource(MR.strings.page_reader_same),
                TranslationPreferences.PAGE_READER_AI to
                    (readers[TranslationPreferences.PAGE_READER_AI]?.let { engineLabel(it, aiLabel) } ?: aiLabel),
                TranslationPreferences.PAGE_READER_CLAUDE to
                    (readers[TranslationPreferences.PAGE_READER_CLAUDE]?.let { engineLabel(it, aiLabel) } ?: CLAUDE),
            ),
            title = stringResource(MR.strings.pref_read_pages_with),
            subtitle = when ((reader as? PageReaderSetup.Unavailable)?.reason) {
                PageReaderSetup.Reason.NOT_SET_UP -> stringResource(MR.strings.page_reader_not_set_up)
                PageReaderSetup.Reason.READS_NO_IMAGES -> stringResource(MR.strings.page_reader_reads_no_images)
                null -> "%s"
            },
            onValueChanged = { picked ->
                picked != TranslationPreferences.PAGE_READER_PHONE || ask { graph.pageModels.missingBytes(picked) }
            },
        )
        val own = readers[choice]
        val (settings, watched) = own?.let { settingItems(prefs, it, screenModel) }
            ?: (emptyList<Item>() to emptyList())
        val reading = (reader as? PageReaderSetup.Engine)?.selected?.engine
        return listOf(readWith) + settings + listOfNotNull(reading?.let { imageTestItem(it, watched) }) +
            checkReadingsItem(prefs, reading, visible = reading != null)
    }

    /**
     * Check page readings, for an engine reader: asks before fetching its models, which no page waits on, and says
     * plainly when the [reading] engine charges that a bubble read again is one more paid request.
     */
    @Composable
    internal fun checkReadingsItem(
        prefs: TranslationPreferences,
        reading: TranslationEngine?,
        visible: Boolean,
    ): Preference.PreferenceItem<out Any, out Any> {
        val context = LocalContext.current
        val pageModels = remember { context.appGraph.pageModels }
        val ask = rememberPageModelsAsk(MR.strings.page_check_ask) {
            // On first, so the download it queues fetches the check's models too
            prefs.pageCheckReadings().set(true)
            pageModels.downloadChanged()
        }
        val on by prefs.pageCheckReadings().collectAsState()
        // A download that failed or was cleared leaves it on with nothing to check with, which pages pass silently; one
        // from before Korean's recogniser leaves Korean pages so
        // Read again as a download moves on, so a check whose models just landed stops saying they are missing
        val download by remember { pageModels.state }.collectAsState(initial = null)
        val unfetched = produceState<StringResource?>(null, on, download) {
            value = if (on) {
                withIOContext {
                    when {
                        !pageModels.checksReady() -> MR.strings.pref_page_check_readings_unfetched
                        pageModels.koreanCheckMissing() -> MR.strings.pref_page_check_readings_korean_unfetched
                        else -> null
                    }
                }
            } else {
                null
            }
        }.value
        // As the ask dialogs judge it: only an engine that reads images reads a bubble again
        val paid = (reading as? ReadsImages) != null && reading.chargesPerUse
        return Preference.PreferenceItem.SwitchPreference(
            preference = prefs.pageCheckReadings(),
            title = stringResource(MR.strings.pref_page_check_readings),
            subtitle = stringResource(
                when {
                    unfetched != null -> unfetched
                    paid -> MR.strings.pref_page_check_readings_paid
                    else -> MR.strings.pref_page_check_readings_summary
                },
            ),
            visible = visible,
            onValueChanged = { turnOn -> !turnOn || ask(pageModels::checkMissingBytes) },
        )
    }

    /** Shows [engine] a small picture of text, to tell whether its model reads images before a page is sent. */
    @Composable
    private fun imageTestItem(
        engine: TranslationEngine,
        watched: List<tachiyomi.core.common.preference.Preference<String>>,
    ): Preference.PreferenceItem<out Any, out Any> {
        val passed = stringResource(MR.strings.image_test_passed)
        val noImages = stringResource(MR.strings.image_test_no_images)
        val missed = stringResource(MR.strings.image_test_missed)
        return engineCheckItem(
            engine,
            watched,
            title = stringResource(MR.strings.pref_image_test),
            summary = stringResource(MR.strings.pref_image_test_summary),
            testing = stringResource(MR.strings.image_testing),
        ) {
            val reads = engine as? ReadsImages
            if (reads == null) {
                noImages
            } else {
                // A tap's test of the engine itself, sent once and kept nowhere
                val said = withContext(TESTED) {
                    @OptIn(EngineTransport::class)
                    reads.askAboutImage(ImageCheck.image(), ImageCheck.PROMPT)
                }
                if (ImageCheck.passed(said)) passed else missed.format(said.trim().take(ANSWER_SHOWN))
            }
        }
    }

    // The kinds of text a raw page has lettered, listed in a fixed order whatever order the set is stored in
    @Composable
    private fun pageKindsItem(prefs: TranslationPreferences): Preference.PreferenceItem<out Any, out Any> {
        val entries = pageKindLabels().mapKeys { it.key.name }
        val none = stringResource(MR.strings.page_kinds_none)
        return Preference.PreferenceItem.MultiSelectListPreference(
            preference = prefs.pageKinds(),
            entries = entries,
            title = stringResource(MR.strings.pref_page_kinds),
            subtitleProvider = { value, all ->
                all.filterKeys { it in value }.values.joinToString().ifEmpty { none }
            },
        )
    }

    /**
     * The fonts a page is lettered in, the bubbles' (Comic Neue Bold) and drawn lettering's English (Kaushan Script),
     * or any font the novel reader offers, its bundled OpenDyslexic and the user's own included.
     */
    @Composable
    private fun fontItems(prefs: TranslationPreferences): List<Preference.PreferenceItem<out Any, out Any>> {
        val context = LocalContext.current
        val fonts = remember { context.appGraph.novelFontManager }
        // What the novel reader offers past its source default: the system's families, its bundled faces, the user's
        val added = builtInReaderFonts.drop(1).associate { it.family to it.name } +
            produceState(emptyList<NovelFont>()) { value = fonts.installed() }.value.associate {
                it.fileName to it.displayName
            }
        return listOf(
            Preference.PreferenceItem.ListPreference(
                preference = prefs.letteringFont(),
                entries = mapOf("" to LETTERING_DEFAULT) + added,
                title = stringResource(MR.strings.pref_lettering_font),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = prefs.captionFont(),
                entries = mapOf("" to stringResource(MR.strings.caption_font_same)) + added,
                title = stringResource(MR.strings.pref_caption_font),
                subtitle = stringResource(MR.strings.pref_caption_font_summary),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = prefs.drawnFont(),
                entries = mapOf("" to DRAWN_DEFAULT) + added,
                title = stringResource(MR.strings.pref_drawn_font),
            ),
        )
    }

    @Composable
    private fun detectionItems(prefs: TranslationPreferences): List<Preference.PreferenceItem<out Any, out Any>> {
        val levels = mapOf(
            TranslationPreferences.LESS to stringResource(MR.strings.page_level_less),
            TranslationPreferences.NORMAL to stringResource(MR.strings.page_level_normal),
            TranslationPreferences.MORE to stringResource(MR.strings.page_level_more),
        )
        return listOf(
            Preference.PreferenceItem.ListPreference(
                preference = prefs.pageFindText(),
                entries = levels,
                title = stringResource(MR.strings.pref_page_find_text),
                subtitle = stringResource(MR.strings.pref_page_find_text_summary),
            ),
            Preference.PreferenceItem.ListPreference(
                preference = prefs.pageEraseAround(),
                entries = levels,
                title = stringResource(MR.strings.pref_page_erase_around),
                subtitle = stringResource(MR.strings.pref_page_erase_around_summary),
            ),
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

    /** The page models' size on the device, with Delete; shown only while some are there. */
    @Composable
    private fun pageModelsItem(visible: Boolean): Preference.PreferenceItem<out Any, out Any> {
        val context = LocalContext.current
        val graph = remember { context.appGraph }
        // Bumped after a delete, so the size is read again
        var deletes by remember { mutableIntStateOf(0) }
        val bytes = produceState(0L, deletes) { value = withIOContext { graph.pageModels.bytesOnDisk() } }.value
        var confirming by rememberSaveable { mutableStateOf(false) }
        val failed = stringResource(MR.strings.page_models_delete_failed)
        if (confirming) {
            val dismiss = { confirming = false }
            AlertDialog(
                onDismissRequest = dismiss,
                title = { Text(stringResource(MR.strings.page_models_delete_title)) },
                text = { Text(stringResource(MR.strings.page_models_delete_summary)) },
                dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(MR.strings.action_cancel)) } },
                confirmButton = {
                    TextButton(
                        onClick = {
                            dismiss()
                            graph.appCoroutineScope.launch {
                                val whole = graph.pageModels.delete()
                                withUIContext {
                                    deletes++
                                    if (!whole) context.toast(failed)
                                }
                            }
                        },
                    ) { Text(stringResource(MR.strings.action_delete)) }
                },
            )
        }
        return Preference.PreferenceItem.TextPreference(
            title = stringResource(MR.strings.pref_page_models),
            subtitle = Formatter.formatShortFileSize(context, bytes),
            onClick = { confirming = true },
            visible = visible && bytes > 0,
        )
    }

    // Claude's own name, the same in every language
    private const val CLAUDE = "Claude"

    // Enough of a wrong answer to see what the model made of the picture
    private const val ANSWER_SHOWN = 80

    // More than a few at once only queues requests behind the engine's spacing
    private const val MAX_PARALLEL = 4

    // The bundled font's own name, the same in every language
    private const val LETTERING_DEFAULT = "Comic Neue"
    private const val DRAWN_DEFAULT = "Kaushan Script"

    // The subtitle is a format string, so a literal % in a value would break it
    private fun String.escaped() = replace("%", "%%")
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
                            languageName(language),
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

/** Each kind of manga page text by its name in the app, in declaration order. */
@Composable
fun pageKindLabels(): Map<RegionKind, String> = mapOf(
    RegionKind.SPEECH to stringResource(MR.strings.page_kind_speech),
    RegionKind.CAPTION to stringResource(MR.strings.page_kind_captions),
    RegionKind.SFX to stringResource(MR.strings.page_kind_sound_effects),
    RegionKind.SIGN to stringResource(MR.strings.page_kind_signs),
)

// ML Kit's built-in model, which it cannot delete
private const val ENGLISH = "en"

private typealias Item = Preference.PreferenceItem<out Any, out Any>

// A test the user tapped, or one run by itself on an engine that charges nothing, is agreed to for its one request
private val TESTED = SpendGate({ true }) { true }
