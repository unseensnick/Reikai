package reikai.presentation.reader.settings

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import dev.icerock.moko.resources.StringResource
import eu.kanade.presentation.components.TabbedDialog
import eu.kanade.presentation.components.TabbedDialogPaddings
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import eu.kanade.tachiyomi.ui.reader.viewer.Viewer
import eu.kanade.tachiyomi.util.system.hasDisplayCutout
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.LocalLibrary
import mihon.icons.materialsymbols.rounded.Palette
import mihon.icons.materialsymbols.rounded.Translate
import reikai.domain.novel.NovelPreferences
import reikai.domain.reader.ChapterTitleFormat
import reikai.domain.reader.ReaderProgressSize
import reikai.novel.font.NovelFont
import reikai.presentation.icons.Contrast
import reikai.presentation.icons.RecordVoiceOver
import reikai.presentation.icons.ReikaiIcons
import reikai.presentation.icons.TouchApp
import reikai.presentation.reader.ReaderDisplayFilters
import reikai.presentation.reader.ReaderFlash
import reikai.presentation.reader.ReaderRanges
import reikai.presentation.reader.ReaderTextSettings
import reikai.presentation.reader.ReaderTranslation
import reikai.presentation.reader.ViewportAutoScroll
import reikai.presentation.reader.autoScrollSpeedLabel
import reikai.presentation.reader.readerFlashColors
import reikai.util.scaled
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.components.SliderItem
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import eu.kanade.presentation.more.settings.Preference as SettingsPreference

/**
 * What the in-reader settings sheet edits, answered per content type so the compiler makes both
 * readers fill every tab. The filters are the session's own set, shared by both page sets.
 */
sealed interface ReaderSettingsPages {
    val filters: ReaderDisplayFilters

    data class Manga(
        val viewModel: ReaderSettingsViewModel,
        override val filters: ReaderDisplayFilters,
        /** The running viewer, which outlives no Activity, so the retained [viewModel] cannot hold it. */
        val viewer: StateFlow<Viewer?>,
    ) : ReaderSettingsPages

    data class Novel(
        val preferences: NovelPreferences,
        val textSettings: ReaderTextSettings,
        override val filters: ReaderDisplayFilters,
        /** The novel's own rotation flag and its setter, as the session answers them. */
        val orientation: Flow<Int>,
        val onChangeOrientation: (Int) -> Unit,
        /** The fonts the user added, listed off the main thread when the font picker opens. */
        val installedFonts: suspend () -> List<NovelFont>,
    ) : ReaderSettingsPages
}

/**
 * The tabs in their order. Both readers share all of them but Read aloud, which only a novel has, so the
 * sheet reads the same whichever is open.
 */
private enum class ReaderSettingsTab(val titleRes: StringResource, val icon: ImageVector) {
    Reading(MR.strings.pref_category_reading, MaterialSymbols.Rounded.LocalLibrary),
    Appearance(MR.strings.pref_category_appearance, MaterialSymbols.Rounded.Palette),
    Controls(MR.strings.reader_settings_controls, ReikaiIcons.TouchApp),
    ReadAloud(MR.strings.pref_category_read_aloud, ReikaiIcons.RecordVoiceOver),
    Translation(MR.strings.pref_category_translation, MaterialSymbols.Rounded.Translate),
    Filters(MR.strings.reader_settings_filters, ReikaiIcons.Contrast),
}

/**
 * The reader's settings sheet, opened from the bar's gear. The Filters tab drops the dim and the menus
 * so the page it tints stays in view.
 */
@Composable
fun ReaderSettingsSheet(
    pages: ReaderSettingsPages,
    autoScrollRunning: Boolean,
    onToggleAutoScroll: () -> Unit,
    /** How the viewport showing now auto-scrolls, which decides whether the rate is an interval or a speed. */
    autoScroll: ViewportAutoScroll?,
    onDismissRequest: () -> Unit,
    onShowMenus: () -> Unit,
    onHideMenus: () -> Unit,
    /** The open series' translation, its own tab; null for a type that is not translated. */
    translation: ReaderTranslation? = null,
) {
    val tabs = ReaderSettingsTab.entries.filter {
        when (it) {
            ReaderSettingsTab.ReadAloud -> pages is ReaderSettingsPages.Novel
            ReaderSettingsTab.Translation -> translation != null
            else -> true
        }
    }
    val tabTitles = tabs.map { stringResource(it.titleRes) }
    val pagerState = rememberPagerState { tabs.size }

    BoxWithConstraints {
        TabbedDialog(
            modifier = Modifier.heightIn(max = maxHeight * 0.75f),
            onDismissRequest = {
                onDismissRequest()
                onShowMenus()
            },
            tabTitles = tabTitles,
            pagerState = pagerState,
            tabIcons = tabs.map { it.icon },
            scrollableTabs = true,
        ) { page ->
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window

            LaunchedEffect(pagerState.currentPage) {
                if (tabs[pagerState.currentPage] == ReaderSettingsTab.Filters) {
                    window?.setDimAmount(0f)
                    onHideMenus()
                } else {
                    window?.setDimAmount(0.5f)
                    onShowMenus()
                }
            }

            Column(
                modifier = Modifier
                    .padding(vertical = TabbedDialogPaddings.Vertical)
                    .verticalScroll(rememberScrollState()),
            ) {
                when (tabs[page]) {
                    ReaderSettingsTab.Reading -> when (pages) {
                        is ReaderSettingsPages.Manga -> MangaReadingPage(pages.viewModel, pages.viewer)
                        is ReaderSettingsPages.Novel -> NovelReadingPage(pages)
                    }
                    ReaderSettingsTab.Appearance -> when (pages) {
                        is ReaderSettingsPages.Manga -> MangaAppearancePage(pages.viewModel, pages.viewer)
                        is ReaderSettingsPages.Novel -> NovelAppearancePage(pages)
                    }
                    ReaderSettingsTab.Controls -> {
                        AutoScrollRows(autoScrollRunning, onToggleAutoScroll, autoScroll)
                        when (pages) {
                            is ReaderSettingsPages.Manga -> MangaControlsPage(pages.viewModel, pages.viewer)
                            is ReaderSettingsPages.Novel -> NovelControlsPage(pages)
                        }
                    }
                    ReaderSettingsTab.ReadAloud -> if (pages is ReaderSettingsPages.Novel) {
                        NovelReadAloudPage(pages.preferences)
                    }
                    ReaderSettingsTab.Translation -> translation?.let { ReaderTranslationPage(it) }
                    ReaderSettingsTab.Filters -> {
                        ReaderFiltersPage(filters = pages.filters)
                        if (pages is ReaderSettingsPages.Manga) MangaShaderFilters(pages.viewModel, pages.viewer)
                    }
                }
            }
        }
    }
}

/** Whether auto-scroll runs now, and its rate, the same rows for either reader. */
@Composable
private fun ColumnScope.AutoScrollRows(running: Boolean, onToggle: () -> Unit, shape: ViewportAutoScroll?) {
    CheckboxItem(label = stringResource(MR.strings.pref_auto_scroll), checked = running, onClick = onToggle)
    when (shape) {
        is ViewportAutoScroll.Stepped -> {
            val seconds by shape.intervalSeconds.collectAsState()
            SliderItem(
                value = seconds,
                valueRange = ReaderRanges.autoScrollIntervalSeconds,
                label = stringResource(MR.strings.pref_auto_scroll_interval),
                valueString = stringResource(MR.strings.seconds_short, seconds),
                onChange = shape.intervalSeconds::set,
                pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }
        is ViewportAutoScroll.Continuous -> {
            val speedPref = shape.speed.scaled(ReaderRanges.TENTHS)
            val speed by speedPref.collectAsState()
            SliderItem(
                value = speed,
                valueRange = ReaderRanges.autoScrollSpeedTenths,
                label = stringResource(MR.strings.pref_auto_scroll_speed),
                valueString = autoScrollSpeedLabel(speed),
                onChange = speedPref::set,
                pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
            )
        }
        null -> Unit
    }
}

/** The entry's own rotation, which both readers store per entry and offer first on the Reading tab. */
@Composable
internal fun ColumnScope.EntryRotationRow(flagValue: Int?, onChange: (ReaderOrientation) -> Unit) {
    val selected = ReaderOrientation.fromPreference(flagValue)
    SettingsChipRow(MR.strings.rotation_type) {
        ReaderOrientation.entries.forEach {
            FilterChip(
                selected = it == selected,
                onClick = { onChange(it) },
                label = { Text(stringResource(it.stringRes)) },
            )
        }
    }
}

/**
 * What the screen around the page shows, the same rows in the same order for either reader. Only the
 * progress label differs: manga counts pages, a novel shows a percentage.
 */
@Composable
internal fun ColumnScope.ReaderPageRows(
    titleFormat: Preference<ChapterTitleFormat>,
    progressLabel: StringResource,
    showProgress: Preference<Boolean>,
    showTimeLeft: Preference<Boolean>,
    progressSize: Preference<ReaderProgressSize>,
    progressBacked: Preference<Boolean>,
    fullscreen: Preference<Boolean>,
    drawUnderCutout: Preference<Boolean>,
    keepScreenOn: Preference<Boolean>,
) {
    val selectedFormat by titleFormat.collectAsState()
    SettingsChipRow(MR.strings.pref_chapter_title_format) {
        ChapterTitleFormat.entries.forEach {
            FilterChip(
                selected = selectedFormat == it,
                onClick = { titleFormat.set(it) },
                label = { Text(stringResource(it.titleRes)) },
            )
        }
    }
    CheckboxItem(label = stringResource(progressLabel), pref = showProgress)
    CheckboxItem(label = stringResource(MR.strings.pref_show_time_left), pref = showTimeLeft)
    if (progressBarShown(showProgress, showTimeLeft)) {
        val selectedSize by progressSize.collectAsState()
        SettingsChipRow(MR.strings.pref_progress_size) {
            ReaderProgressSize.entries.forEach {
                FilterChip(
                    selected = selectedSize == it,
                    onClick = { progressSize.set(it) },
                    label = { Text(progressSizeLabel(it)) },
                )
            }
        }
        CheckboxItem(label = stringResource(MR.strings.pref_progress_backed), pref = progressBacked)
    }
    CheckboxItem(label = stringResource(MR.strings.pref_fullscreen), pref = fullscreen)
    val isFullscreen by fullscreen.collectAsState()
    if (LocalActivity.current?.hasDisplayCutout() == true && isFullscreen) {
        CheckboxItem(label = stringResource(MR.strings.pref_cutout_short), pref = drawUnderCutout)
    }
    CheckboxItem(label = stringResource(MR.strings.pref_keep_screen_on), pref = keepScreenOn)
}

/**
 * The settings screens' progress rows, fed what [ReaderPageRows] is fed, so the size and the backing
 * show only while something draws the progress bar, as in the sheet.
 */
@Composable
internal fun readerProgressPreferenceItems(
    progressLabel: StringResource,
    showProgress: Preference<Boolean>,
    showTimeLeft: Preference<Boolean>,
    progressSize: Preference<ReaderProgressSize>,
    progressBacked: Preference<Boolean>,
): List<SettingsPreference.PreferenceItem<out Any, out Any>> {
    val barShown = progressBarShown(showProgress, showTimeLeft)
    return listOf(
        SettingsPreference.PreferenceItem.SwitchPreference(
            preference = showProgress,
            title = stringResource(progressLabel),
        ),
        SettingsPreference.PreferenceItem.SwitchPreference(
            preference = showTimeLeft,
            title = stringResource(MR.strings.pref_show_time_left),
        ),
        SettingsPreference.PreferenceItem.ListPreference(
            preference = progressSize,
            entries = ReaderProgressSize.entries.associateWith { progressSizeLabel(it) },
            title = stringResource(MR.strings.pref_progress_size),
            visible = barShown,
        ),
        SettingsPreference.PreferenceItem.SwitchPreference(
            preference = progressBacked,
            title = stringResource(MR.strings.pref_progress_backed),
            visible = barShown,
        ),
    )
}

/** Whether the progress bar draws, which the progress size and backing apply to. */
@Composable
private fun progressBarShown(showProgress: Preference<Boolean>, showTimeLeft: Preference<Boolean>): Boolean {
    val isProgressShown by showProgress.collectAsState()
    val isTimeLeftShown by showTimeLeft.collectAsState()
    return isProgressShown || isTimeLeftShown
}

/** The e-ink flash after a page turn, the same rows for either reader. */
@Composable
internal fun ColumnScope.ReaderFlashRows(flash: ReaderFlash) {
    val flashPageState by flash.onPageChange.collectAsState()
    CheckboxItem(label = stringResource(MR.strings.pref_flash_page), pref = flash.onPageChange)
    if (!flashPageState) return
    val flashMillis by flash.durationMillis.collectAsState()
    SliderItem(
        value = flashMillis / ReaderRanges.FLASH_STEP_MILLIS,
        valueRange = ReaderRanges.flashDurationSteps,
        label = stringResource(MR.strings.pref_flash_duration),
        valueString = stringResource(MR.strings.pref_flash_duration_summary, flashMillis),
        onChange = { flash.durationMillis.set(it * ReaderRanges.FLASH_STEP_MILLIS) },
        pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    )
    val flashInterval by flash.pageInterval.collectAsState()
    SliderItem(
        value = flashInterval,
        valueRange = ReaderRanges.flashPageInterval,
        label = stringResource(MR.strings.pref_flash_page_interval),
        valueString = pluralStringResource(MR.plurals.pref_pages, flashInterval, flashInterval),
        onChange = { flash.pageInterval.set(it) },
        pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    )
    val flashColor by flash.color.collectAsState()
    SettingsChipRow(MR.strings.pref_flash_with) {
        readerFlashColors.forEach { (labelRes, value) ->
            FilterChip(
                selected = flashColor == value,
                onClick = { flash.color.set(value) },
                label = { Text(stringResource(labelRes)) },
            )
        }
    }
}

/** Which side the rail sits on and how tall it is, once the reader's own gate has shown the rail. */
@Composable
internal fun ColumnScope.ReaderRailRows(onLeft: Preference<Boolean>, height: Preference<Int>) {
    CheckboxItem(label = stringResource(MR.strings.pref_webtoon_vertical_navigator_on_left), pref = onLeft)
    val railHeight by height.collectAsState()
    SliderItem(
        value = railHeight,
        valueRange = ReaderRanges.railHeightPercent,
        steps = ReaderRanges.railHeightSteps,
        label = stringResource(MR.strings.pref_vertical_navigator_height),
        onChange = height::set,
        pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    )
}

/**
 * Volume-key paging and its direction, the same rows for either reader, plus how far a press moves
 * where the running viewer [scrolls]: a paged one turns a whole page, so there is no distance to choose.
 */
@Composable
internal fun ColumnScope.VolumeKeyRows(
    enabled: Preference<Boolean>,
    inverted: Preference<Boolean>,
    scrollFraction: Preference<Float>,
    scrolls: Boolean,
) {
    val volumeKeys by enabled.collectAsState()
    CheckboxItem(label = stringResource(MR.strings.pref_read_with_volume_keys), pref = enabled)
    if (!volumeKeys) return
    CheckboxItem(label = stringResource(MR.strings.pref_read_with_volume_keys_inverted), pref = inverted)
    if (!scrolls) return
    val percentPref = remember(scrollFraction) { scrollFraction.scaled(ReaderRanges.PERCENT) }
    val percent by percentPref.collectAsState()
    SliderItem(
        value = percent,
        valueRange = ReaderRanges.volumeKeyScrollPercent,
        label = stringResource(MR.strings.pref_volume_keys_scroll_amount),
        valueString = "$percent%",
        onChange = percentPref::set,
        pillColor = MaterialTheme.colorScheme.surfaceContainerHighest,
    )
}

/** A size by its multiple of the default, which says exactly how much larger each step draws. */
@Composable
internal fun progressSizeLabel(size: ReaderProgressSize): String = when (size) {
    ReaderProgressSize.DEFAULT -> stringResource(MR.strings.label_default)
    else -> stringResource(MR.strings.pref_progress_size_scale, size.scale.toString().removeSuffix(".0"))
}
