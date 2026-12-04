package eu.kanade.tachiyomi.ui.reader.setting

import dev.icerock.moko.resources.StringResource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import reikai.domain.novel.NovelPreferences
import reikai.util.inOrderOf
import tachiyomi.core.common.preference.Preference
import tachiyomi.i18n.MR

/**
 * Reader bottom-bar buttons the user picks, shared by the manga and novel readers. Ported from Komikku,
 * trimmed to buttons backed by existing reader actions; the two-page-spread buttons are omitted.
 *
 * [scope] gates which content type may offer a button. [arranged] filters by it for the settings pickers
 * and the bar alike, and is the only guard: the action row draws every button it is handed.
 */
enum class ReaderBottomButton(val value: String, val stringRes: StringResource, val scope: Scope) {
    ViewChapters("vc", MR.strings.action_view_chapters, Scope.Both),
    WebView("wb", MR.strings.action_open_in_web_view, Scope.Both),
    Browser("br", MR.strings.action_open_in_browser, Scope.Both),
    Share("sh", MR.strings.action_share, Scope.Both),
    ReadingMode("rm", MR.strings.viewer, Scope.Both),
    Rotation("rot", MR.strings.rotation_type, Scope.Both),
    CropBorders("cb", MR.strings.pref_crop_borders, Scope.Manga),
    Autoscroll("as", MR.strings.pref_auto_scroll, Scope.Both),
    KeepScreenOn("ks", MR.strings.pref_keep_screen_on, Scope.Both),
    BionicReading("bi", MR.strings.pref_bionic_reading, Scope.Novel),
    Theme("th", MR.strings.pref_category_theme, Scope.Novel),
    TextSize("ts", MR.strings.pref_reader_text_size, Scope.Novel),
    ReadAloud("ra", MR.strings.pref_category_read_aloud, Scope.Novel),
    ScrollToTop("top", MR.strings.action_scroll_to_top, Scope.Both),
    Grayscale("gs", MR.strings.pref_grayscale, Scope.Both),
    Characters("chr", MR.strings.action_characters, Scope.Both),

    /**
     * The sheet's gear, which is placed like any button but never hidden, since it is the way into the
     * sheet. Declared last, so a stored order that predates it draws it last, where it always was.
     */
    Settings("st", MR.strings.action_settings, Scope.Both),
    ;

    enum class Scope { Manga, Novel, Both }

    /** One reader's bar settings, held with the scope they belong to so no caller can mix readers. */
    class BarPreferences private constructor(
        val scope: Scope,
        val selection: Preference<Set<String>>,
        val order: Preference<List<String>>,
        val filled: Preference<Boolean>,
    ) {
        companion object {
            fun manga(preferences: ReaderPreferences) =
                BarPreferences(
                    Scope.Manga,
                    preferences.readerBottomButtons,
                    preferences.readerBottomButtonOrder,
                    preferences.readerBottomButtonsFilled,
                )

            fun novel(preferences: NovelPreferences) =
                BarPreferences(
                    Scope.Novel,
                    preferences.readerBottomButtons(),
                    preferences.readerBottomButtonOrder(),
                    preferences.readerBottomButtonsFilled(),
                )

            fun of(scope: Scope, reader: ReaderPreferences, novel: NovelPreferences) = when (scope) {
                Scope.Manga -> manga(reader)
                Scope.Novel -> novel(novel)
                Scope.Both -> error("No reader draws a bar for $scope")
            }
        }
    }

    companion object {
        /** Buttons a given reader is allowed to offer (its own scope plus the shared [Scope.Both]). */
        fun offeredIn(scope: Scope) = entries.filter { it.scope == scope || it.scope == Scope.Both }

        /**
         * The buttons a reader draws: those [selected] that [scope] offers, in the stored [order]. Order and
         * selection are separate preferences so the selection's stored set, and the carries that add to
         * it, stay as they were; a selected button the order does not name follows in declaration order,
         * which is also the order the bar drew before it could be arranged.
         */
        fun ordered(selected: Set<String>, order: List<String>, scope: Scope): List<ReaderBottomButton> =
            arranged(order, scope).filter { it == Settings || it.value in selected }

        /** Every button [scope] offers, in the stored [order], so a button switched off keeps its place. */
        fun arranged(order: List<String>, scope: Scope): List<ReaderBottomButton> =
            offeredIn(scope).inOrderOf(order) { it.value }

        /** [ordered], kept current as either preference changes. Both readers draw their bar through it. */
        fun orderedChanges(preferences: BarPreferences): Flow<List<ReaderBottomButton>> =
            combine(preferences.selection.changes(), preferences.order.changes()) { buttons, arranged ->
                ordered(buttons, arranged, preferences.scope)
            }

        /** Manga reader defaults. */
        val BUTTONS_DEFAULTS = setOf(
            ViewChapters,
            ReadingMode,
            Rotation,
            CropBorders,
        ).map { it.value }.toSet()

        /**
         * Novel reader defaults (the Settings gear is always drawn, so it is not listed here). Text
         * size and theme are on because they are the quickest way to change either while reading.
         */
        val NOVEL_BUTTONS_DEFAULTS = setOf(
            ViewChapters,
            Rotation,
            TextSize,
            Theme,
            ReadAloud,
        ).map { it.value }.toSet()
    }
}
