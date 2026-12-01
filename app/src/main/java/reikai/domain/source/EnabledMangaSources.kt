package reikai.domain.source

import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.source.Source

/**
 * Which manga sources Browse has switched on, as the preferences read when this was built: the source's language
 * enabled and the source itself not turned off. The global search keeps Mihon's own copy
 * (SearchViewModel.searchableSources), which also lets the local source through.
 */
class EnabledMangaSources(preferences: SourcePreferences) {
    private val languages = preferences.enabledLanguages.get()
    private val turnedOff = preferences.disabledSources.get()

    fun isTurnedOff(source: Source): Boolean = "${source.id}" in turnedOff

    fun isEnabled(source: Source): Boolean = source.lang in languages && !isTurnedOff(source)
}
