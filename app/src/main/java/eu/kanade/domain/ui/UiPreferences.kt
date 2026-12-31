package eu.kanade.domain.ui

import android.text.format.DateFormat
import com.materialkolor.PaletteStyle
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.ui.model.AppTheme
import eu.kanade.domain.ui.model.TabletUiMode
import eu.kanade.domain.ui.model.ThemeMode
import eu.kanade.domain.ui.model.TimeFormat
import eu.kanade.tachiyomi.util.system.DeviceUtil
import eu.kanade.tachiyomi.util.system.isDynamicColorAvailable
import logcat.LogPriority
import reikai.domain.details.ReadButtonSide
import reikai.domain.stats.StatsShortcut
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import tachiyomi.core.common.util.system.logcat
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.util.Locale

@Inject
@SingleIn(AppScope::class)
class UiPreferences(
    preferenceStore: PreferenceStore,
) {

    val themeMode: Preference<ThemeMode> = preferenceStore.getEnum("pref_theme_mode_key", ThemeMode.SYSTEM)

    val appTheme: Preference<AppTheme> = preferenceStore.getEnum(
        "pref_app_theme",
        if (DeviceUtil.isDynamicColorAvailable) {
            AppTheme.MONET
        } else {
            AppTheme.DEFAULT
        },
    )

    val themeDarkAmoled: Preference<Boolean> = preferenceStore.getBoolean("pref_theme_dark_amoled_key", false)

    // RK --> the Custom theme's seed color and palette style, under Komikku's keys
    val customThemeSeed: Preference<Int> = preferenceStore.getInt("pref_color_theme", 0xFFDF0090.toInt())

    val customThemeStyle: Preference<PaletteStyle> =
        preferenceStore.getEnum("pref_custom_theme_style_key", PaletteStyle.Fidelity)
    // RK <--

    val relativeTime: Preference<Boolean> = preferenceStore.getBoolean("relative_time_v2", true)

    val dateFormat: Preference<String> = preferenceStore.getString("app_date_format", "")

    val timeFormat: Preference<TimeFormat> = preferenceStore.getEnum("app_time_format", TimeFormat.FOLLOW_LANGUAGE)

    val tabletUiMode: Preference<TabletUiMode> = preferenceStore.getEnum("tablet_ui_mode", TabletUiMode.AUTOMATIC)

    val imagesInDescription: Preference<Boolean> = preferenceStore.getBoolean("pref_render_images_description", true)

    // RK --> Updates and History as one Recents tab, off so nothing moves until it is asked for
    val combinedRecentsTab: Preference<Boolean> = preferenceStore.getBoolean("pref_combined_recents_tab", false)

    val statsShortcut: Preference<StatsShortcut> = preferenceStore.getEnum("pref_stats_shortcut", StatsShortcut.OFF)

    // The details screen's scroll actions, as top bar icons until moved to the menu.
    val detailsScrollActionsInMenu: Preference<Boolean> =
        preferenceStore.getBoolean("pref_details_scroll_actions_in_menu", false)

    val readButtonSide: Preference<ReadButtonSide> =
        preferenceStore.getEnum("pref_read_button_side", ReadButtonSide.RIGHT)
    // RK <--

    // RK --> cover-based theming
    val themeCoverBased: Preference<Boolean> = preferenceStore.getBoolean("pref_theme_cover_based_key", true)

    val themeCoverBasedStyle: Preference<PaletteStyle> =
        preferenceStore.getEnum("pref_theme_cover_based_style_key", PaletteStyle.Vibrant)

    val coverVibrantColors: Preference<Set<String>> = preferenceStore.getStringSet("cover_vibrant_colors", emptySet())

    // How many rows of adult-source page-preview thumbnails to show on details (0 = off).
    val previewsRowCount: Preference<Int> = preferenceStore.getInt("pref_previews_row_count", 4)
    // RK <--

    companion object {
        fun dateFormat(format: String, locale: Locale): DateTimeFormatter = when (format) {
            "" -> DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale)
            else -> DateTimeFormatter.ofPattern(format, locale)
        }

        fun timeFormat(timeFormat: TimeFormat, locale: Locale, is24HourSystem: Boolean): DateTimeFormatter {
            if (timeFormat == TimeFormat.FOLLOW_LANGUAGE) {
                return DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
            }

            val use24Hours = uses24Hours(timeFormat, locale, is24HourSystem)
            val skeleton = if (use24Hours) "Hm" else "hm"
            val pattern = DateFormat.getBestDateTimePattern(locale, skeleton)
            return try {
                DateTimeFormatter.ofPattern(pattern, locale)
            } catch (e: IllegalArgumentException) {
                val fallbackPattern = if (use24Hours) "HH:mm" else "h:mm a"
                logcat(LogPriority.ERROR, e) {
                    "Failed to apply best pattern ('$pattern'), falling back to '$fallbackPattern'"
                }
                DateTimeFormatter.ofPattern(fallbackPattern, locale)
            }
        }

        fun uses24Hours(timeFormat: TimeFormat, locale: Locale, is24HourSystem: Boolean): Boolean = when (timeFormat) {
            TimeFormat.FOLLOW_LANGUAGE -> {
                val pattern = DateTimeFormatterBuilder.getLocalizedDateTimePattern(
                    null,
                    FormatStyle.SHORT,
                    IsoChronology.INSTANCE,
                    locale,
                )
                'H' in pattern || 'k' in pattern
            }

            TimeFormat.FOLLOW_SYSTEM -> is24HourSystem
            TimeFormat.HOURS_24 -> true
            TimeFormat.HOURS_12 -> false
        }

        fun dateTimeFormat(
            dateFormat: String,
            timeFormat: TimeFormat,
            locale: Locale,
            is24HourSystem: Boolean,
        ): DateTimeFormatter {
            return DateTimeFormatterBuilder()
                .append(dateFormat(dateFormat, locale))
                .appendLiteral(' ')
                .append(timeFormat(timeFormat, locale, is24HourSystem))
                .toFormatter(locale)
        }
    }
}
