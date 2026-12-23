package reikai.domain.source

import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.MR

/** How a Browse Sources row draws its Latest button. */
enum class SourceLatestButtonStyle(val titleRes: StringResource) {
    TEXT(MR.strings.pref_source_latest_button_text),
    ICON(MR.strings.pref_source_latest_button_icon),
    HIDDEN(MR.strings.pref_source_latest_button_hidden),
}
