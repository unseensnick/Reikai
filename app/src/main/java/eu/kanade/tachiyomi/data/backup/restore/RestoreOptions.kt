package eu.kanade.tachiyomi.data.backup.restore

import dev.icerock.moko.resources.StringResource
import tachiyomi.i18n.MR

data class RestoreOptions(
    val libraryEntries: Boolean = true,
    val categories: Boolean = true,
    val appSettings: Boolean = true,
    val extensionStores: Boolean = true,
    val sourceSettings: Boolean = true,
    // RK: saved browse searches and the Browse feed built on them.
    val savedSearches: Boolean = true,
    // RK: the backup's extension apps and plugins this device lacks, from repos it has or the user trusts.
    val extensions: Boolean = true,
    // RK: a series already in the library keeps its own categories; off is Mihon's, the backup's win.
    val keepLibraryCategories: Boolean = false,
) {

    fun asBooleanArray() = booleanArrayOf(
        libraryEntries,
        categories,
        appSettings,
        extensionStores,
        sourceSettings,
        savedSearches, // RK
        extensions, // RK
        keepLibraryCategories, // RK
    )

    // RK: savedSearches and extensions count too
    fun canRestore() =
        libraryEntries || categories || appSettings || extensionStores || sourceSettings || savedSearches ||
            extensions

    companion object {
        val options = listOf(
            Entry(
                label = MR.strings.label_library,
                getter = RestoreOptions::libraryEntries,
                setter = { options, enabled -> options.copy(libraryEntries = enabled) },
            ),
            Entry(
                label = MR.strings.categories,
                getter = RestoreOptions::categories,
                setter = { options, enabled -> options.copy(categories = enabled) },
            ),
            Entry(
                label = MR.strings.app_settings,
                getter = RestoreOptions::appSettings,
                setter = { options, enabled -> options.copy(appSettings = enabled) },
            ),
            Entry(
                label = MR.strings.extensionStores,
                getter = RestoreOptions::extensionStores,
                setter = { options, enabled -> options.copy(extensionStores = enabled) },
            ),
            Entry(
                label = MR.strings.source_settings,
                getter = RestoreOptions::sourceSettings,
                setter = { options, enabled -> options.copy(sourceSettings = enabled) },
            ),
            // RK: the feed and the searches saved on a source.
            Entry(
                label = MR.strings.backup_feed_and_saved_searches,
                getter = RestoreOptions::savedSearches,
                setter = { options, enabled -> options.copy(savedSearches = enabled) },
            ),
            // RK -->
            Entry(
                label = MR.strings.restore_keep_library_categories,
                summary = MR.strings.restore_keep_library_categories_summary,
                getter = RestoreOptions::keepLibraryCategories,
                setter = { options, enabled -> options.copy(keepLibraryCategories = enabled) },
                enabled = { it.libraryEntries && it.categories },
            ),
            // RK <--
            // RK
            Entry(
                label = MR.strings.restore_install_extensions,
                getter = RestoreOptions::extensions,
                setter = { options, enabled -> options.copy(extensions = enabled) },
            ),
        )

        fun fromBooleanArray(array: BooleanArray) = RestoreOptions(
            libraryEntries = array[0],
            categories = array[1],
            appSettings = array[2],
            extensionStores = array[3],
            sourceSettings = array[4],
            // RK: see BackupOptions.fromBooleanArray.
            savedSearches = array.getOrElse(5) { true },
            extensions = array.getOrElse(6) { true }, // RK
            keepLibraryCategories = array.getOrElse(7) { false }, // RK
        )
    }

    data class Entry(
        val label: StringResource,
        val getter: (RestoreOptions) -> Boolean,
        val setter: (RestoreOptions, Boolean) -> RestoreOptions,
        val enabled: (RestoreOptions) -> Boolean = { true }, // RK
        val summary: StringResource? = null, // RK: a line under the label saying what the option does
    )
}
