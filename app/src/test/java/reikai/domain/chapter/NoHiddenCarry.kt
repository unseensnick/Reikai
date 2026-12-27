package reikai.domain.chapter

import reikai.domain.manga.MangaPreferences
import reikai.domain.novel.NovelPreferences
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/** A hidden mark carry over a store where nothing is hidden, for a test about something else. */
fun noHiddenCarry() = InMemoryPreferenceStore().let { HiddenChapterCarry(MangaPreferences(it), NovelPreferences(it)) }
