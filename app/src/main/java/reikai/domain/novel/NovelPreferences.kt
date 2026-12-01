package reikai.domain.novel

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderBottomButton
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences.ReaderHideThreshold
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences.TappingInvertMode
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import reikai.domain.novel.model.NovelMigrationFlag
import reikai.domain.novel.tts.TtsHighlightColors
import reikai.domain.novel.tts.TtsHighlightStyle
import reikai.domain.reader.AUTO_SCROLL_INTERVAL_DEFAULT_SECONDS
import reikai.domain.reader.AUTO_SCROLL_SPEED_DEFAULT
import reikai.domain.reader.BOTTOM_ZONE_DEFAULT_PERCENT
import reikai.domain.reader.CONTINUOUS_COMPLETE_PERCENT
import reikai.domain.reader.CONTRAST_DEFAULT_PERCENT
import reikai.domain.reader.ChapterTitleFormat
import reikai.domain.reader.ReaderProgressSize
import reikai.domain.reader.VOLUME_KEY_SCROLL_DEFAULT_FRACTION
import reikai.domain.source.NovelIconHints
import reikai.novel.content.NovelSnippetKind
import reikai.presentation.reader.readerDarkPreset
import reikai.util.getStringList
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences

/**
 * Net-new preferences for light novels: sources, installs, updates, the reader and the library. Key
 * strings are stored on every install and restored verbatim from backups, so renaming one needs a
 * migration that moves the value.
 */
@Inject
@SingleIn(AppScope::class)
class NovelPreferences(
    private val preferenceStore: PreferenceStore,
) {

    /**
     * Canonicalized plugin .js URLs the user has installed. The plugin id is not stored here: it is
     * read from each plugin after load, so an unloadable plugin (404, parse error) can still be
     * uninstalled by removing its URL.
     */
    fun installedPluginUrls() = preferenceStore.getStringSet("ln_installed_plugin_urls", emptySet())

    /**
     * Per-plugin metadata side-table keyed by the same canonicalized URL as [installedPluginUrls].
     * Carries the registry's icon URL (so the sources list renders real icons), version, and lang.
     */
    fun installedPluginMetadata() = preferenceStore.getObjectFromString(
        key = "ln_installed_plugin_metadata",
        defaultValue = emptyMap(),
        serializer = ::encodePluginMetadata,
        deserializer = { decodePluginMetadata(it) },
    )

    /**
     * Last-known display identity (name, icon, lang) per plugin id, kept so the Browse migration list
     * can render a source whose plugin is no longer installed (manga-stub parity). Written on every
     * source load/install and deliberately NOT pruned on uninstall, so the row survives removal. A
     * restore adds the name the backup recorded for a source it lacks; one never seen falls back to its raw id.
     */
    fun seenNovelSources() = preferenceStore.getObjectFromString(
        key = SEEN_NOVEL_SOURCES_KEY,
        defaultValue = emptyMap(),
        serializer = ::encodeSeenNovelSources,
        deserializer = { decodeSeenNovelSources(it) },
    )

    /**
     * How many times a novel download folder re-home was asked for since the last run settled them, 0 when none is
     * owed. Device state. A count rather than a flag, so a mark made during a run outlives that run's settle.
     */
    fun novelDownloadRehomeMarks() =
        preferenceStore.getInt(Preference.appStateKey("novel_download_rehome_marks"), 0)

    /** Owes the novel download re-home one more run. */
    fun markDownloadRehomeOwed() = synchronized(rehomeLock) {
        novelDownloadRehomeMarks().let { it.set(it.get() + 1) }
    }

    /** Settles the re-home a run began at [marks], unless a mark was made since. */
    fun settleDownloadRehome(marks: Int) = synchronized(rehomeLock) {
        novelDownloadRehomeMarks().let { if (it.get() == marks) it.set(0) }
    }

    /** Icons for a novel app whose own icon shows nothing, gathered from the store and repo listings. */
    fun novelIconHints() = preferenceStore.getObjectFromString(
        key = "novel_icon_hints",
        defaultValue = NovelIconHints(),
        serializer = { metadataJson.encodeToString(NovelIconHints.serializer(), it) },
        deserializer = {
            runCatching {
                metadataJson.decodeFromString(NovelIconHints.serializer(), it)
            }.getOrElse { NovelIconHints() }
        },
    )

    /**
     * Adds to [novelIconHints], writing only when something changed. Locked, since repos fetched in
     * parallel each read, merge and write, and an unlocked write drops the other's hints.
     */
    fun addIconHints(
        packages: Map<String, String>,
        siteIcons: List<Pair<String?, String>>,
    ) = synchronized(iconHintsLock) {
        val hints = novelIconHints()
        val current = hints.get()
        val updated = current.plus(packages, siteIcons)
        if (updated != current) hints.set(updated)
    }

    private val iconHintsLock = Any()

    /**
     * Plugin repo URLs (i.e. `plugins.min.json` registries) the user added. Distinct from
     * [installedPluginUrls]: this tracks repos (sources of plugins); that tracks the individual
     * `.js` URLs actually installed.
     */
    fun addedRepoUrls() = preferenceStore.getStringSet("novel_added_repo_urls", emptySet())

    /** Ids of the installed plugins a repo offers a newer version of; the Browse badge counts them. */
    fun pendingPluginUpdates() = preferenceStore.getStringSet("ln_plugin_updates_pending", emptySet())

    /** Last successful update-check timestamp (millis); gates the on-launch path to skip if recent. App-state,
     *  so a restore does not bring another device's check time and skip this one's next check. */
    fun lastLnPluginCheck() = preferenceStore.getLong(Preference.appStateKey("ln_plugin_last_check"), 0L)

    /** Epoch-millis the last novel library update started; feeds the shared Updates "Last updated"
     *  line. App-state (not backed up), mirroring manga's [LibraryPreferences.lastUpdatedTimestamp]. */
    fun novelLibraryUpdateLastTimestamp() =
        preferenceStore.getLong(Preference.appStateKey("novel_library_update_last_timestamp"), 0L)

    // Global chapter sort / filter / display defaults. A novel falls back to these unless its
    // own `chapterFlags` local bit is set (see [reikai.domain.novel.model.NovelChapterFlags]). Stored
    // as the same bitmask values the per-novel flags use, so "Set as default" is a straight copy.

    /** Default chapter sort method (source order / number / upload date) as the SORTING_MASK bits. */
    fun defaultChapterSortOrder() = preferenceStore.getLong("ln_default_chapter_sort", 0L)

    /** Default chapter sort direction; true = newest/highest first (matches the manga default). */
    fun defaultChapterSortDescending() = preferenceStore.getBoolean("ln_default_chapter_sort_desc", true)

    /** Default unread filter as the READ_MASK bits (0 = show all). */
    fun defaultChapterFilterUnread() = preferenceStore.getLong("ln_default_chapter_filter_unread", 0L)

    /** Default bookmarked filter as the BOOKMARKED_MASK bits (0 = show all). */
    fun defaultChapterFilterBookmarked() = preferenceStore.getLong("ln_default_chapter_filter_bookmarked", 0L)

    /** Default downloaded filter as the DOWNLOADED_MASK bits (0 = show all). */
    fun defaultChapterFilterDownloaded() = preferenceStore.getLong("ln_default_chapter_filter_downloaded", 0L)

    /** Default display: true shows "Chapter N", false shows the source chapter title. */
    fun defaultChapterHideTitles() = preferenceStore.getBoolean("ln_default_chapter_hide_titles", false)

    /**
     * Chapters the user manually hid (e.g. a source's own duplicate listings). Each entry is the
     * restore-stable key `"<source>|<chapterUrl>"` (no local novel id, so it survives a backup
     * restore where novels are re-inserted with new ids). Backed up automatically as a normal pref.
     */
    fun hiddenChapters() = preferenceStore.getStringSet("novel_hidden_chapters", emptySet())

    // Reader display + theme. Renaming a key needs a migration that moves the value (see the class KDoc).

    fun readerFontSize() = preferenceStore.getInt("ln_reader_font_size_sp", 16)
    fun readerLineSpacing() = preferenceStore.getFloat("ln_reader_line_spacing", 1.5f)
    fun readerTextAlign() = preferenceStore.getObjectFromString(
        "ln_reader_text_align",
        NovelTextAlign.LEFT,
        NovelTextAlign::value,
        NovelTextAlign::of,
    )
    fun readerFontFamily() = preferenceStore.getString("ln_reader_font_family", "")

    /**
     * The four page margins, in dp, at tsundoku's defaults. The top is the odd one out on purpose:
     * it clears the status bar and the reader's own top bar. They replaced a single padding value,
     * whose key [DEAD_READER_PADDING_KEY] is carried into the sides by [carryReaderPaddingToMargins].
     */
    fun readerMarginTop() = preferenceStore.getInt("ln_reader_margin_top", 50)
    fun readerMarginBottom() = preferenceStore.getInt("ln_reader_margin_bottom", 16)
    fun readerMarginLeft() = preferenceStore.getInt("ln_reader_margin_left", 16)
    fun readerMarginRight() = preferenceStore.getInt("ln_reader_margin_right", 16)

    /**
     * Carries a retired [DEAD_READER_PADDING_KEY] value into the left and right margins, the edges it
     * padded in every build that shipped it; top and bottom keep their own defaults. Shared, because a
     * backup restore owes the same carry as the upgrade migration and can land the old key after that
     * migration has already run.
     */
    fun carryReaderPaddingToMargins(padding: Int) {
        readerMarginLeft().set(padding)
        readerMarginRight().set(padding)
    }

    /**
     * First-line indent and the gap between paragraphs, both as a multiple of the font size so they
     * scale with it. Spacing is the whole gap rather than an addition to one, so zero genuinely
     * closes it up, and the default is chosen by eye rather than taken from tsundoku's 0.5: theirs
     * sits on top of a blank line our renderer removes, which makes the same number draw differently.
     */
    fun readerParagraphIndent() = preferenceStore.getFloat("ln_reader_paragraph_indent", 0f)
    fun readerParagraphSpacing() = preferenceStore.getFloat("ln_reader_paragraph_spacing", 1.5f)

    /** Hold the screen awake while reading (Android FLAG_KEEP_SCREEN_ON). Separate from the manga
     *  reader's key on purpose, not twin debt to unify: see docs/dev/subsystems/architecture.md. */
    fun readerKeepScreenOn() = preferenceStore.getBoolean("ln_reader_keep_screen_on", false)

    /** Default reader orientation for novels with no per-novel override, the novel twin of the manga
     *  reader's `defaultOrientationType`, pinned by ReaderProviderConformanceTest. Stores a
     *  [ReaderOrientation] `flagValue`. */
    fun readerDefaultOrientation() =
        preferenceStore.getInt("ln_reader_default_orientation", ReaderOrientation.FREE.flagValue)

    /** Which renderer a novel opens in. Native is the default, as it is in tsundoku. */
    fun readerRenderingMode() =
        preferenceStore.getEnum("ln_reader_rendering_mode", NovelRenderingMode.NATIVE)

    /** Whether a chapter scrolls or turns a page at a time, and which way its pages turn. */
    fun readerPageLayout() = preferenceStore.getEnum("ln_reader_page_layout", NovelPageLayout.SCROLL)

    // The reader defaults novels share with manga are read off Mihon's declarations, as the download and
    // update defaults below are, so an upstream change reaches both readers. Only defaultValue() is read.
    private val mangaReaderDefaults by lazy { ReaderPreferences(preferenceStore) }

    /** Two pages side by side while paged, by manga's dual page view rule, kept apart from manga's setting. */
    fun readerDualPageView() =
        preferenceStore.getEnum("ln_reader_dual_page_view", mangaReaderDefaults.dualPageView.defaultValue())

    /** The space a spread adds between its two pages' inner margins, in percent of a page's width. */
    fun readerSpreadGap() = preferenceStore.getInt("ln_reader_spread_gap", mangaReaderDefaults.spreadGap.defaultValue())

    /** The e-ink flash after a page turn, kept apart from the manga reader's so each type has its own. */
    fun readerFlashOnPageChange() = preferenceStore.getBoolean(
        "ln_reader_flash",
        mangaReaderDefaults.flashOnPageChange.defaultValue(),
    )

    fun readerFlashDurationMillis() =
        preferenceStore.getInt("ln_reader_flash_duration", mangaReaderDefaults.flashDurationMillis.defaultValue())

    fun readerFlashPageInterval() = preferenceStore.getInt(
        "ln_reader_flash_interval",
        mangaReaderDefaults.flashPageInterval.defaultValue(),
    )

    fun readerFlashColor() = preferenceStore.getEnum(
        "ln_reader_flash_mode",
        mangaReaderDefaults.flashColor.defaultValue(),
    )

    /** When true the reader follows the system light/dark mode; otherwise the chosen preset wins. */
    fun readerFollowSystemTheme() = preferenceStore.getBoolean("ln_reader_follow_system_theme", true)
    fun readerBackgroundColor() = preferenceStore.getString("ln_reader_bg_color", readerDarkPreset.background)
    fun readerTextColor() = preferenceStore.getString("ln_reader_text_color", readerDarkPreset.textColor)

    // The page's brightness and colour treatment (ReaderDisplayFilters), the novel reader's own values.
    // The first five keys are the old novel reader's, so what a user set there carries over.
    fun readerCustomBrightness() = preferenceStore.getBoolean("ln_reader_custom_brightness", false)
    fun readerCustomBrightnessValue() = preferenceStore.getInt("ln_reader_custom_brightness_value", 0)
    fun readerColorFilter() = preferenceStore.getBoolean("ln_reader_color_filter", false)
    fun readerColorFilterValue() = preferenceStore.getInt("ln_reader_color_filter_value", 0)
    fun readerColorFilterMode() = preferenceStore.getInt("ln_reader_color_filter_mode", 0)
    fun readerGrayscale() = preferenceStore.getBoolean("ln_reader_grayscale", false)
    fun readerInvertedColors() = preferenceStore.getBoolean("ln_reader_inverted_colors", false)
    fun readerContrast() = preferenceStore.getInt("ln_reader_contrast", CONTRAST_DEFAULT_PERCENT)

    /** When on, the reader's next/previous skip a chapter whose number matches the one just read (the
     *  same-number duplicates a cross-source merge produces). Reading-navigation only, non-destructive. */
    fun readerSkipDuplicateChapters() = preferenceStore.getBoolean("ln_reader_skip_duplicate_chapters", false)

    /**
     * Forward-only skips, twin of the manga reader's `skipRead` / `skipFiltered`, pinned by reading their
     * defaults. Their own keys rather than the manga ones, so a reader can skip read chapters in one
     * library and not the other.
     */
    fun readerSkipRead() = preferenceStore.getBoolean(
        "ln_reader_skip_read",
        mangaReaderDefaults.skipRead.defaultValue(),
    )

    fun readerSkipFiltered() = preferenceStore.getBoolean(
        "ln_reader_skip_filtered",
        mangaReaderDefaults.skipFiltered.defaultValue(),
    )

    /**
     * The progress rail's side and height. Unlike the manga reader's pair these are never gated on a
     * reading mode, only on [readerUseRail]; the manga rows are hidden until a vertical navigator is
     * switched on, which used to leave a novel reader's rail configured by settings the user could not
     * see. Defaults match the manga ones.
     */
    fun readerRailOnLeft() = preferenceStore.getBoolean(
        "ln_reader_rail_on_left",
        mangaReaderDefaults.verticalNavigatorOnLeft.defaultValue(),
    )

    /** The vertical rail on the page's edge, or off for the horizontal slider above the bar's buttons. */
    fun readerUseRail() = preferenceStore.getBoolean("ln_reader_use_rail", true)

    /** Off hides the rail and the slider both, moving the chapter buttons into the bar. The manga twin is
     *  `ReaderPreferences.showNavigator`, and both answer the host through `ReaderNavigatorShape`. */
    fun readerShowNavigator() = preferenceStore.getBoolean(
        "ln_reader_show_navigator",
        mangaReaderDefaults.showNavigator.defaultValue(),
    )

    /**
     * Whether a novel session hides the system bars and draws under the cutout. Its own pair for the
     * same reason the rail's is: the manga screen's switches are where a novel reader cannot find
     * them, and the two readers are configured from different screens. Defaults match manga's.
     */
    fun readerFullscreen() = preferenceStore.getBoolean(
        "ln_reader_fullscreen",
        mangaReaderDefaults.fullscreen.defaultValue(),
    )

    fun readerDrawUnderCutout() = preferenceStore.getBoolean(
        "ln_reader_cutout_short",
        mangaReaderDefaults.drawUnderCutout.defaultValue(),
    )

    fun readerRailHeight() = preferenceStore.getInt(
        "ln_reader_rail_height",
        mangaReaderDefaults.verticalNavigatorHeight.defaultValue(),
    )

    /** When on, tapping "next" marks the chapter you skipped away from as read (forward only), the novel
     *  twin of the manga reader's mark-read-on-skip, pinned by MarkReadOnSkipConformanceTest. Opt-in. */
    fun readerMarkReadOnSkip() = preferenceStore.getBoolean("ln_reader_mark_read_on_skip", false)

    // Text-to-speech, read by ReadAloudController and the settings screen.

    /** Chosen `TextToSpeech` engine package (e.g. `com.google.android.tts`); empty = system default. */
    fun readerTtsEngine() = preferenceStore.getString("ln_reader_tts_engine", "")

    /** Chosen voice name within the engine (the `Voice.name` id); empty = engine default. */
    fun readerTtsVoice() = preferenceStore.getString("ln_reader_tts_voice", "")

    /** Sets the engine. A voice belongs to the engine offering it, so switching engines clears the voice. */
    fun setReaderTtsEngine(enginePackage: String) {
        if (enginePackage != readerTtsEngine().get()) readerTtsVoice().set("")
        readerTtsEngine().set(enginePackage)
    }

    /** Base language codes (e.g. `en`, `ja`) the voice picker is filtered to. Empty = show every
     *  language the engine offers. */
    fun readerTtsLanguages() = preferenceStore.getStringSet("ln_reader_tts_languages", emptySet())

    /** Speech rate multiplier (0.1..5.0; 1.0 = normal). */
    fun readerTtsRate() = preferenceStore.getFloat("ln_reader_tts_rate", 1.0f)

    /** Speech pitch multiplier (0.1..5.0; 1.0 = normal). */
    fun readerTtsPitch() = preferenceStore.getFloat("ln_reader_tts_pitch", 1.0f)

    /** When the chapter finishes reading aloud, auto-advance to the next chapter and keep reading. */
    fun readerTtsAutoPageAdvance() = preferenceStore.getBoolean("ln_reader_tts_auto_page_advance", false)

    /** Scroll the spoken paragraph near the top (vs centering it) as TTS advances. */
    fun readerTtsScrollToTop() = preferenceStore.getBoolean("ln_reader_tts_scroll_to_top", true)

    /** Mark the paragraph being spoken. Off still follows it on screen when [readerTtsKeepInView] is on. */
    fun readerTtsHighlight() = preferenceStore.getBoolean("ln_reader_tts_highlight", true)

    /** Mark the sentence being spoken rather than its paragraph, which speaks one sentence per utterance. */
    fun readerTtsHighlightSentence() = preferenceStore.getBoolean("ln_reader_tts_highlight_sentence", false)

    fun readerTtsHighlightStyle() =
        preferenceStore.getEnum("ln_reader_tts_highlight_style", TtsHighlightStyle.BACKGROUND)

    /** Packed ARGB: the mark itself, and the text drawn over a background mark. */
    fun readerTtsHighlightColor() =
        preferenceStore.getInt("ln_reader_tts_highlight_color", TtsHighlightColors.DEFAULT_HIGHLIGHT)

    fun readerTtsHighlightTextColor() =
        preferenceStore.getInt("ln_reader_tts_highlight_text_color", TtsHighlightColors.DEFAULT_TEXT)

    /** Scroll the spoken paragraph back on screen when it is not fully on it. */
    fun readerTtsKeepInView() = preferenceStore.getBoolean("ln_reader_tts_keep_in_view", true)

    /** Whether the read-aloud controls float over the reader. Hiding them leaves playback running. */
    fun readerTtsControlsVisible() = preferenceStore.getBoolean("ln_reader_tts_controls_visible", false)

    /** Bold the start of each word (bionic reading) to ease skimming. */
    fun readerBionicReading() = preferenceStore.getBoolean("ln_reader_bionic_reading", false)

    /**
     * Opens the WebView reader to Chrome's remote inspector and shows its script errors as toasts. Off by
     * default: the inspector switch is process-wide, so it opens every WebView in the app while on.
     */
    fun readerWebViewDevTools() = preferenceStore.getBoolean(WEBVIEW_DEV_TOOLS_KEY, false)

    /** Show a chapter as the markup it carries, as text, to see what a source actually sends. */
    fun readerShowRawHtml() = preferenceStore.getBoolean("ln_reader_show_raw_html", false)

    /** Collapse large runs of blank space between paragraphs. */
    fun readerRemoveExtraSpacing() = preferenceStore.getBoolean("ln_reader_remove_extra_spacing", false)

    /** Show the always-on reading percentage while reading (chrome hidden), the novel twin of the manga
     *  reader's "Show page number", pinned by [reikai.presentation.reader.ReaderProvider.showProgress],
     *  which the shared engine draws for both. On by default (matches manga and LNReader). */
    fun readerShowProgressPercentage() = preferenceStore.getBoolean("ln_reader_show_progress_percentage", true)

    fun readerShowTimeLeft() = preferenceStore.getBoolean("ln_reader_show_time_left", false)

    fun readerProgressSize() = preferenceStore.getEnum("ln_reader_progress_size", ReaderProgressSize.DEFAULT)

    fun readerProgressBacked() = preferenceStore.getBoolean("ln_reader_progress_backed", false)

    /** How far into a chapter, as a whole percent, a novel counts it as read. */
    fun readerMarkReadPercent() = preferenceStore.getInt("ln_reader_mark_read_percent", CONTINUOUS_COMPLETE_PERCENT)

    /** What the reader's bar calls the open chapter. Name, the default, is what the bar always showed. */
    fun readerChapterTitleFormat() = preferenceStore.getEnum(
        "ln_reader_chapter_title_format",
        ChapterTitleFormat.NAME,
    )

    /**
     * How a tap on the page is read, kept apart for paged and scrolling reading as manga keeps its pager's and
     * long strip's. Paged defaults to manga's pager layout, so a tap at the side turns the page; scrolling to
     * Disabled, which toggles the chrome wherever the page is tapped.
     */
    fun readerTapLayout(paged: Boolean) = if (paged) {
        preferenceStore.getEnum("ln_reader_tap_layout_paged", NovelTapLayout.RIGHT_AND_LEFT)
    } else {
        preferenceStore.getEnum("ln_reader_tap_layout", NovelTapLayout.DISABLED)
    }

    /** Name the reading mode when a novel opens, as manga's `showReadingMode` does; a setting of its own. */
    fun readerShowReadingMode() = preferenceStore.getBoolean("ln_reader_show_reading_mode", true)

    /** Show the tap zones when a novel opens, the twin of the manga reader's `showNavigationOverlayOnStart`,
     *  pinned by `ReaderNavigationOverlayState.setNavigation`, which both readers hand it to. */
    fun readerShowTapZonesOnStart() = preferenceStore.getBoolean(
        "ln_reader_show_navigation_overlay_on_start",
        mangaReaderDefaults.showNavigationOverlayOnStart.defaultValue(),
    )

    fun readerTapInvert(paged: Boolean) =
        preferenceStore.getEnum(
            if (paged) "ln_reader_tap_invert_paged" else "ln_reader_tap_invert",
            TappingInvertMode.NONE,
        )

    /** Sets [paged]'s [layout], replacing an inversion it cannot draw as manga's `setTapLayout` does. */
    fun setReaderTapLayout(paged: Boolean, layout: NovelTapLayout) {
        readerTapLayout(paged).set(layout)
        readerTapInvert(paged).fitTo(layout)
    }

    /** The bottom layout's zone, as a percentage of the page's height. */
    fun readerTapBottomZoneHeight() = preferenceStore.getInt(
        "ln_reader_tap_bottom_zone_height",
        BOTTOM_ZONE_DEFAULT_PERCENT,
    )

    /**
     * Carries the retired [DEAD_READER_TAP_TO_SCROLL_KEY] switch into [readerTapLayout]: on was the thirds
     * layout, off toggled the chrome everywhere. Shared, because a backup restore lands the old key after
     * the upgrade migration has run.
     */
    fun carryReaderTapToScroll(enabled: Boolean) {
        readerTapLayout(paged = false).set(if (enabled) NovelTapLayout.THIRDS else NovelTapLayout.DISABLED)
    }

    /** Slide a paged turn as manga's pager does; off turns at once, which an e-ink screen wants. */
    fun readerPageTransitions() = preferenceStore.getBoolean(
        "ln_reader_page_transitions",
        mangaReaderDefaults.pageTransitions.defaultValue(),
    )

    /** Swipe left / right to go to the next / previous chapter. */
    fun readerSwipeGestures() = preferenceStore.getBoolean("ln_reader_swipe_gestures", false)

    /** Start auto-scroll when the reader opens. Running it from the bar or the sheet never writes this. */
    fun readerAutoScrollOnOpen() = preferenceStore.getBoolean("ln_reader_auto_scroll_on_open", false)

    /**
     * Carries the retired [DEAD_READER_AUTO_SCROLL_KEY], which was whether the scroll ran, into
     * [readerAutoScrollOnOpen]: a reader who left it on keeps it starting. Shared with the restorer,
     * because a backup lands the old key after the upgrade migration has run.
     */
    fun carryReaderAutoScroll(enabled: Boolean) {
        readerAutoScrollOnOpen().set(enabled)
    }

    /** Auto-scroll speed in CSS pixels per frame (~60fps). */
    fun readerAutoScrollSpeed() = preferenceStore.getFloat("ln_reader_auto_scroll_speed", AUTO_SCROLL_SPEED_DEFAULT)

    /** Seconds per page while auto-scroll turns pages, in paged reading. */
    fun readerAutoScrollInterval() = preferenceStore.getInt(
        "ln_reader_auto_scroll_interval",
        AUTO_SCROLL_INTERVAL_DEFAULT_SECONDS,
    )

    /** Scroll the chapter with the hardware volume keys (down = forward), twin of the manga reader's
     *  `readWithVolumeKeys`, pinned by `volumeKeysActive`, which both readers answer it through. Intercepted at
     *  the host window; off by default. */
    fun readerUseVolumeButtons() = preferenceStore.getBoolean("ln_reader_use_volume_buttons", false)

    /** Swap which volume key scrolls forward vs back, mirroring `readWithVolumeKeysInverted`. */
    fun readerVolumeButtonsInverted() = preferenceStore.getBoolean("ln_reader_volume_buttons_inverted", false)

    /** How far one volume press scrolls, as a fraction of the screen height (LNReader's default is
     *  0.75, leaving a quarter-screen overlap for reading continuity). */
    fun readerVolumeButtonsFraction() = preferenceStore.getFloat(
        "ln_reader_volume_buttons_fraction",
        VOLUME_KEY_SCROLL_DEFAULT_FRACTION,
    )

    /** How far a finger scroll must move before the menu hides, the novel twin of the manga reader's
     *  `readerHideThreshold`, pinned by MenuHideOnScroll, which every renderer hides the menu through.
     *  Both read the distance off the shared [ReaderHideThreshold]. */
    fun readerHideThreshold() = preferenceStore.getEnum(
        "ln_reader_hide_threshold",
        mangaReaderDefaults.readerHideThreshold.defaultValue(),
    )

    /** Reopen a read chapter where it was left rather than at its start, as the manga reader's
     *  [ReaderPreferences.preserveReadingPosition]. */
    fun readerPreserveReadingPosition() = preferenceStore.getBoolean("ln_reader_preserve_reading_position", false)

    /** User-selected bottom-bar buttons for the novel reader (the novel twin of the manga
     *  [ReaderPreferences.readerBottomButtons], pinned by [ReaderBottomButton.orderedChanges], which both
     *  readers draw their bar from). Values are [ReaderBottomButton.value] codes. */
    fun readerBottomButtons() =
        preferenceStore.getStringSet("ln_reader_bottom_buttons", ReaderBottomButton.NOVEL_BUTTONS_DEFAULTS)

    /** The order of [readerBottomButtons], as codes; empty draws them in declaration order. */
    fun readerBottomButtonOrder() = preferenceStore.getStringList("ln_reader_bottom_button_order")

    /** The novel reader's own [ReaderPreferences.readerBottomButtonsFilled]. */
    fun readerBottomButtonsFilled() = preferenceStore.getBoolean("ln_reader_bottom_buttons_filled", false)

    /**
     * Puts the read-aloud button on a customised bar, for someone whose retired read-aloud switch was on:
     * a stored bar never sees a new default. Shared, because a backup restore owes the same carry as
     * the upgrade migration and can land the old switch after that migration has already run.
     */
    fun addReadAloudButtonToCustomisedBar() {
        val buttons = readerBottomButtons()
        if (buttons.isSet()) buttons.set(buttons.get() + ReaderBottomButton.ReadAloud.value)
    }

    // Chapter text pipeline. Applied to the chapter body before it is rendered, in the order
    // [reikai.novel.content.NovelContentPipeline] runs its stages.

    /** Drop a heading at the top of the body that repeats the chapter name the reader already shows. */
    fun readerHideChapterTitle() = preferenceStore.getBoolean("ln_reader_hide_chapter_title", false)

    /** Lowercase the whole chapter body. */
    fun readerForceLowercase() = preferenceStore.getBoolean("ln_reader_force_lowercase", false)

    /** Strip `img` / `video` / `audio` tags from the chapter body. */
    fun readerBlockMedia() = preferenceStore.getBoolean("ln_reader_block_media", false)

    /** Keep a chapter's own `style` blocks, `style` attributes and stylesheet links. Only a WebView
     *  renderer can honour this: a TextView draws CSS as visible text, so it strips it whatever this
     *  says. */
    fun readerKeepEmbeddedCss() = preferenceStore.getBoolean("ln_reader_keep_embedded_css", true)

    /** Keep a chapter's own code: its `script` blocks, event-handler attributes and `javascript:`
     *  URLs. Off by default: they are the source page's own code (ads, loaders, analytics) rather than
     *  chapter content. */
    fun readerKeepEmbeddedJs() = preferenceStore.getBoolean("ln_reader_keep_embedded_js", false)

    /** Let the chapter's own font declarations stand instead of the reader's chosen face. Only the
     *  WebView renderer can honour this, since a chapter's CSS never reaches the text renderer. */
    fun readerUseOriginalFonts() = preferenceStore.getBoolean("ln_reader_use_original_fonts", false)

    /** Let the chapter's own styling win over the reader's display settings, rather than the reader
     *  forcing size, colour and spacing over it. Off, because a source that styles for its own site
     *  otherwise overrides the theme the reader chose. */
    fun readerSourceCssPriority() = preferenceStore.getBoolean("ln_reader_source_css_priority", false)

    /** Let a long-press select the chapter text. The native renderer gives up following links for it,
     *  because selection needs the movement method that dispatches the drag. The WebView one keeps its
     *  links. */
    fun readerTextSelectable() = preferenceStore.getBoolean("ln_reader_text_selectable", false)

    /** Keep the neighbouring chapters loaded so reading runs on past a chapter's end. Off makes each
     *  chapter its own page, which some readers want as the place they stop. */
    fun readerSeamlessChapters() = preferenceStore.getBoolean("ln_reader_seamless_chapters", true)

    /** How far into a chapter, as a whole percent, the next one is added below it. It is fetched on open either way. */
    fun readerAutoLoadNextAt() = preferenceStore.getInt("ln_reader_auto_load_next_at", 95)

    /** The novel reader's own copy of manga's `alwaysShowChapterTransition` setting, because each reader
     *  keeps its own settings. Off draws the marker between two chapters only where chapters are missing;
     *  the marker after the last chapter shows either way. */
    fun readerAlwaysShowChapterTransition() =
        preferenceStore.getBoolean(
            "ln_reader_always_show_chapter_transition",
            mangaReaderDefaults.alwaysShowChapterTransition.defaultValue(),
        )

    /** Insert paragraph breaks into chapters that arrive as one unbroken block of text. */
    fun readerAutoSplitText() = preferenceStore.getBoolean("ln_reader_auto_split_text", false)

    /** Words to pass before an auto-split break looks for the next sentence end. The splitter floors
     *  this at 20, so a smaller value does not shred the text. */
    fun readerAutoSplitWordCount() = preferenceStore.getInt("ln_reader_auto_split_word_count", 50)

    /** User find/replace rules, a JSON array of [reikai.novel.content.NovelRegexReplacement]. */
    fun readerRegexReplacements() = preferenceStore.getString("ln_reader_regex_replacements", "[]")

    /** CSS the WebView reader adds to every chapter page, a JSON array of [reikai.novel.content.NovelCodeSnippet]. */
    fun readerCssSnippets() = preferenceStore.getString(CSS_SNIPPETS_KEY, "[]")

    /** JavaScript the WebView reader runs on every chapter page, in the same shape as [readerCssSnippets]. */
    fun readerJsSnippets() = preferenceStore.getString(JS_SNIPPETS_KEY, "[]")

    fun readerSnippets(kind: NovelSnippetKind) = when (kind) {
        NovelSnippetKind.CSS -> readerCssSnippets()
        NovelSnippetKind.JS -> readerJsSnippets()
    }

    // Library.

    /** Category a newly favorited novel auto-lands in, the novel twin of manga's
     *  [LibraryPreferences.defaultCategory], pinned by the `resolveDefaultCategoryIds` kernel both adders
     *  call. -1 = prompt for a category when the user has any. */
    fun defaultNovelCategory() = preferenceStore.getInt("default_novel_category", -1)

    /** Hide the inline "N missing chapters" separators and the header warning in the details chapter
     *  list, the novel twin of manga's [LibraryPreferences.hideMissingChapters], pinned by
     *  DetailsGapConformanceTest. */
    fun hideMissingChapters() = preferenceStore.getBoolean("novel_hide_missing_chapters", false)

    // Downloads. Renaming a key needs a migration that moves the value (see the class KDoc).

    // The defaults are manga's own, read off Mihon's declarations as the update defaults below are.
    private val mangaDownloadDefaults by lazy { DownloadPreferences(preferenceStore) }

    /** Delete a downloaded chapter's offline copy once it's marked read by hand, not by finishing it in the reader. */
    fun removeAfterMarkedAsRead() = preferenceStore.getBoolean(
        "novel_remove_after_marked_as_read",
        mangaDownloadDefaults.removeAfterMarkedAsRead.defaultValue(),
    )

    /** Keep only the last N chapters finished in the reader downloaded (a rolling buffer), deleted on
     *  leaving it; the novel twin of manga's `removeAfterReadSlots`, pinned by the `chapterToDeleteBehind`
     *  kernel both readers call. -1 = off; 0 = delete the just-read chapter; 1 = keep 1 back, etc.
     *  Independent of [removeAfterMarkedAsRead], which is for marking by hand. */
    fun removeAfterReadSlots() = preferenceStore.getInt(
        "novel_remove_after_read_slots",
        mangaDownloadDefaults.removeAfterReadSlots.defaultValue(),
    )

    /** When false (default), never auto-delete a bookmarked chapter on read. Twin of manga's
     *  `removeBookmarkedChapters`, pinned by MarkReadDeleteConformanceTest over the `removableDownloads`
     *  kernel both removal paths call. */
    fun removeBookmarkedChapters() = preferenceStore.getBoolean(
        "novel_remove_bookmarked",
        mangaDownloadDefaults.removeBookmarkedChapters.defaultValue(),
    )

    /** Category ids whose novels' chapters are never auto-deleted on read. Twin of manga's
     *  `removeExcludeCategories`, pinned by MarkReadDeleteConformanceTest over the `removableDownloads`
     *  kernel both removal paths call. */
    fun removeExcludeCategories() = preferenceStore.getStringSet(
        "novel_remove_exclude_categories",
        mangaDownloadDefaults.removeExcludeCategories.defaultValue(),
    )

    /** Download the next N unread, un-downloaded chapters as you read (download-ahead). 0 = off. Twin
     *  of manga's `autoDownloadWhileReading`, pinned by the kernel both readers call,
     *  `chaptersToDownloadAhead` in `reikai/domain/reader/ChapterNeighbours.kt`. */
    fun autoDownloadWhileReading() = preferenceStore.getInt(
        "novel_auto_download_while_reading",
        mangaDownloadDefaults.autoDownloadWhileReading.defaultValue(),
    )

    /** The shortest wait between two downloaded chapters from one source; see `DownloadPacing`. */
    fun downloadChapterDelayMs() = preferenceStore.getLong("novel_download_chapter_delay_ms", 500L)

    /** A source's own delay, overriding [downloadChapterDelayMs], as `sourceId=ms` entries. */
    fun downloadSourceDelays() = preferenceStore.getStringSet("novel_download_source_delays", emptySet())

    /** Download a novel's new chapters when an update finds them, as `FilterNovelChaptersForDownload` decides. */
    fun downloadNewChapters() = preferenceStore.getBoolean(
        "novel_download_new_chapters",
        mangaDownloadDefaults.downloadNewChapters.defaultValue(),
    )

    /** When auto-downloading, skip a new chapter whose number matches one already read (avoids
     *  re-downloading a source's duplicate listing of a chapter you've finished). */
    fun downloadNewUnreadChaptersOnly() = preferenceStore.getBoolean(
        "novel_download_new_unread_chapters_only",
        mangaDownloadDefaults.downloadNewUnreadChaptersOnly.defaultValue(),
    )

    /** Restrict auto-download to novels in these categories (empty = all). Mirrors the manga keys,
     *  pinned by DownloadNewChaptersConformanceTest. */
    fun downloadNewChapterCategories() = preferenceStore.getStringSet(
        "novel_download_new_categories",
        mangaDownloadDefaults.downloadNewChapterCategories.defaultValue(),
    )

    fun downloadNewChapterCategoriesExclude() = preferenceStore.getStringSet(
        "novel_download_new_categories_exclude",
        mangaDownloadDefaults.downloadNewChapterCategoriesExclude.defaultValue(),
    )

    // Background chapter updates.

    // The update defaults are manga's own, read off Mihon's declarations so an upstream change reaches
    // novels too. Only defaultValue() is read, so this instance never touches the manga keys.
    private val mangaUpdateDefaults by lazy { LibraryPreferences(preferenceStore) }

    /** How often the background novel-update job runs, in hours; 0 is off. */
    fun libraryUpdateInterval() = preferenceStore.getInt(
        "novel_library_update_interval",
        mangaUpdateDefaults.autoUpdateInterval.defaultValue(),
    )

    /** Device conditions gating the background job, in the manga restriction keys. */
    fun libraryUpdateDeviceRestrictions() = preferenceStore.getStringSet(
        "novel_library_update_restrictions",
        mangaUpdateDefaults.autoUpdateDeviceRestrictions.defaultValue(),
    )

    /** Smart-update restrictions, in the manga restriction keys. */
    fun novelUpdateRestrictions() = preferenceStore.getStringSet(
        "novel_library_smart_update",
        mangaUpdateDefaults.autoUpdateMangaRestrictions.defaultValue(),
    )

    /** Categories to include / exclude from the background update (mirrors the manga update categories,
     *  pinned by the `isUpdateScope` kernel both update jobs call). */
    fun novelUpdateCategories() = preferenceStore.getStringSet(
        "novel_library_update_categories",
        mangaUpdateDefaults.updateCategories.defaultValue(),
    )
    fun novelUpdateCategoriesExclude() = preferenceStore.getStringSet(
        "novel_library_update_categories_exclude",
        mangaUpdateDefaults.updateCategoriesExclude.defaultValue(),
    )

    // Source migration.

    /** Last selection in the migrate dialog, as a [NovelMigrationFlag] bitmask. Defaults to all on. */
    fun novelMigrationFlags() = preferenceStore.getInt("novel_migration_flags", NovelMigrationFlag.DEFAULT_BITS)

    // The search and filter prefs below are twins of the manga migration prefs, pinned by
    // MigrationFlowAdapter.readTuning, which both adapters answer and the shared migrate engine applies.
    // Their defaults are read off SourcePreferences, the same way as the update defaults above.
    private val mangaMigrationDefaults by lazy { SourcePreferences(preferenceStore) }

    /** Search a migration with Mihon's deep search. */
    fun novelMigrationDeepSearch() = preferenceStore.getBoolean(
        "novel_migration_deep_search",
        mangaMigrationDefaults.migrationDeepSearchMode.defaultValue(),
    )

    /** Rank a migration's matches by chapter count. */
    fun novelMigrationPrioritizeByChapters() = preferenceStore.getBoolean(
        "novel_migration_prioritize_by_chapters",
        mangaMigrationDefaults.migrationPrioritizeByChapters.defaultValue(),
    )

    /** Hide rows whose search found nothing. */
    fun novelMigrationHideUnmatched() = preferenceStore.getBoolean(
        "novel_migration_hide_unmatched",
        mangaMigrationDefaults.migrationHideUnmatched.defaultValue(),
    )

    /** Hide rows whose match is no further ahead than the entry already is. */
    fun novelMigrationHideWithoutUpdates() = preferenceStore.getBoolean(
        "novel_migration_hide_without_updates",
        mangaMigrationDefaults.migrationHideWithoutUpdates.defaultValue(),
    )

    companion object {
        // Marks come from a restore, a newly seen source and the migration, each on its own thread
        private val rehomeLock = Any()

        private val metadataMapSerializer =
            MapSerializer(String.serializer(), LnInstalledPluginMetadata.serializer())
        private val seenSourcesMapSerializer =
            MapSerializer(String.serializer(), LnSourceIdentity.serializer())
        private val metadataJson = Json { ignoreUnknownKeys = true }

        // Public for the restore screen, which reads a backup's copies of these two without storing them,
        // and for the LNReader import, which writes them into the backup it converts to.
        fun encodePluginMetadata(metadata: Map<String, LnInstalledPluginMetadata>): String =
            metadataJson.encodeToString(metadataMapSerializer, metadata)

        fun encodeSeenNovelSources(sources: Map<String, LnSourceIdentity>): String =
            metadataJson.encodeToString(seenSourcesMapSerializer, sources)

        fun decodePluginMetadata(stored: String): Map<String, LnInstalledPluginMetadata> =
            runCatching { metadataJson.decodeFromString(metadataMapSerializer, stored) }.getOrElse { emptyMap() }

        fun decodeSeenNovelSources(stored: String): Map<String, LnSourceIdentity> =
            runCatching { metadataJson.decodeFromString(seenSourcesMapSerializer, stored) }.getOrElse { emptyMap() }

        const val SEEN_NOVEL_SOURCES_KEY = "ln_seen_novel_sources"

        private const val CSS_SNIPPETS_KEY = "ln_reader_css_snippets"

        /** Named for the restorer, which switches every restored JavaScript snippet off. */
        const val JS_SNIPPETS_KEY = "ln_reader_js_snippets"

        /** Named for the restorer, which never restores the WebView developer tools switched on. */
        const val WEBVIEW_DEV_TOOLS_KEY = "ln_reader_webview_dev_tools"
    }
}

/**
 * The novel reader's retired single-padding key, superseded by the four margins. Its accessor is gone;
 * [mihon.core.migration.migrations.SplitNovelReaderPaddingMigration] and the backup restorer still read
 * it, each through [NovelPreferences.carryReaderPaddingToMargins], which carries it into the left and
 * right margins only.
 */
const val DEAD_READER_PADDING_KEY = "ln_reader_padding"

/** The novel reader's retired tap-to-scroll switch, carried into the tap layouts by [NovelPreferences.carryReaderTapToScroll]. */
const val DEAD_READER_TAP_TO_SCROLL_KEY = "ln_reader_tap_to_scroll"

/** The novel reader's retired auto-scroll switch, carried into start-on-open by
 *  [NovelPreferences.carryReaderAutoScroll]. */
const val DEAD_READER_AUTO_SCROLL_KEY = "ln_reader_auto_scroll"

/** The retired flag a restore set to hold restored plugins until a repo vouched for them; nothing reads it. */
const val DEAD_PLUGINS_NEED_REVALIDATION_KEY = "ln_plugins_need_revalidation"

/**
 * Keys only the retired standalone novel reader wrote: its read-aloud master switch and the floating
 * play control's position. [mihon.core.migration.migrations.AddReadAloudBottomButtonMigration] still
 * reads the switch before [mihon.core.migration.migrations.RetireLegacyNovelReaderKeysMigration] deletes
 * all three.
 */
const val DEAD_READER_TTS_ENABLED_KEY = "ln_reader_tts_enabled"
val DEAD_READER_TTS_BUTTON_KEYS = listOf("ln_reader_tts_button_x", "ln_reader_tts_button_y")
