package exh.md.utils

import android.content.SharedPreferences

/** Which of a title's names to show, as the extension's own "preferredTitle" setting says (Komikku df4533dc4b). */
enum class MdPreferredTitle(val value: String) {
    /** The one in the source's language. */
    EXTENSION("extension"),

    /** The original one in Latin letters, for the languages that have one. */
    ROMANIZED("romanized"),

    /** The one MangaDex lists the title under. */
    MAIN("main"),
    ;

    companion object {
        /** An older extension has only the switch the list replaced, on by default. */
        fun of(preferences: SharedPreferences, dexLang: String): MdPreferredTitle {
            val value = preferences.getString("preferredTitle_$dexLang", null)
            return entries.firstOrNull { it.value == value }
                ?: if (preferences.getBoolean("preferExtensionLangTitle_$dexLang", true)) EXTENSION else MAIN
        }
    }
}
