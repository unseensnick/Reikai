package reikai.presentation.reader

import android.content.Context
import android.view.Menu
import android.view.View
import dev.icerock.moko.resources.StringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/** What translation adds to the menu over selected chapter text, one set in one order for both novel renderers. */
internal enum class ChapterSelectionItem(private val title: StringResource) {
    TRANSLATE(MR.strings.translation_translate),
    SPELL(MR.strings.spell_as),

    /** The WebView page reads its selection only once asked, so there the item says when nothing translated is selected. */
    ORIGINAL(MR.strings.translation_show_original),
    ;

    val id = View.generateViewId()

    companion object {
        /** Adds every item to [menu] while [translationOn], read as the menu opens, and none while it is off. */
        fun addTo(menu: Menu, context: Context, translationOn: Boolean) {
            if (!translationOn) return
            entries.forEach { menu.add(Menu.NONE, it.id, Menu.CATEGORY_SECONDARY, context.stringResource(it.title)) }
        }

        fun of(itemId: Int) = entries.firstOrNull { it.id == itemId }
    }
}
