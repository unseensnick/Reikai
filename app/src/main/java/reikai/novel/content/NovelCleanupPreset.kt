package reikai.novel.content

import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.MR

/**
 * Ready-made cleanup rules for the text sites slip into chapters, after IReader's content filter presets
 * (Apache-2.0). Each match stops at a tag or a line break, since a rule runs over a whole chapter's markup and
 * IReader's open-ended `.*` would take the rest of a one-line chapter with it. A fixed [id] marks one as added.
 */
enum class NovelCleanupPreset(val id: String, val title: StringResource, val pattern: String) {
    NAVIGATION(
        "preset-navigation",
        MR.strings.cleanup_preset_navigation,
        """(?:Use (?:the )?arrow keys|Press [^<\n]{1,40} to|Click [^<\n]{0,40}next)[^<\n]{0,80}chapter""",
    ),
    PROMOTIONS(
        "preset-promotions",
        MR.strings.cleanup_preset_promotions,
        """(?:Read more at|Visit [^<\n]{1,60} for more|Support us at|Join our [^<\n]{0,30}discord)[^<\n]{0,120}""",
    ),
    TRANSLATOR_NOTES(
        "preset-translator-notes",
        MR.strings.cleanup_preset_translator_notes,
        """\[(?:TL|TN|Note):[^\]\n]{0,300}\]""",
    ),
    WATERMARKS(
        "preset-watermarks",
        MR.strings.cleanup_preset_watermarks,
        """(?:This chapter [^<\n]{0,60}uploaded|Stolen from|If you[^<\n]{0,40}reading this)[^<\n]{0,150}""",
    ),
    ;

    /** The rule this preset adds, named [title] in the user's language as it is added. */
    fun rule(title: String) = NovelRegexReplacement(title = title, pattern = pattern, replacement = "", id = id)
}
