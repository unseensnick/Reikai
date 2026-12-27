package reikai.domain.translate

import tachiyomi.core.common.preference.PreferenceStore
import java.util.Locale

/** [TranslationPreferences] with the app in the phone's own language, for a test the app's language is no part of. */
fun TranslationPreferences(preferenceStore: PreferenceStore) =
    TranslationPreferences(preferenceStore, AppLanguage { Locale.getDefault().language })
