package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.translate.TranslationPreferences

/**
 * A chapter's name translated in a request of its own, as a manga chapter's always is and a novel chapter's with
 * Translate chapter names separately on. With that on, no names are asked for, since with them some models keep a
 * title that is also the chapter's heading as it was, and the name is keyed apart, so one kept so is asked again.
 */
@Inject
@SingleIn(AppScope::class)
class ChapterNameTranslation(
    private val preferences: TranslationPreferences,
    private val planning: TranslationPlanning,
    private val seriesSettings: SeriesTranslationSettings,
    private val translator: ChapterTranslator,
    private val storage: TranslationStorage,
) {
    val isOn: Boolean get() = preferences.translateChapterNames().get()

    /** [chapter]'s name from [from] into [to] as far as [consent] allows, while [wanted]; null when not. */
    suspend fun translate(
        chapter: TranslatedChapter,
        from: String,
        to: String,
        consent: Consent,
        wanted: () -> Boolean,
    ): String? {
        val global = planning.global()
        val selected = global.engine ?: return null
        val name = chapter.chapterName
        if (!global.isOn || name.isBlank() || ChapterTranslationService.sameLanguage(from, to)) return null
        if (TranslationPlanning.notReady(selected.engine, from, to) != null) return null
        // A folder whose epochs cannot be read may key the name another way, so it is not paid for now
        val matched =
            seriesSettings.matched(chapter.owner, storage::planStamp) as? SeriesTranslationSettings.Matched.Read
                ?: return null
        val own = matched.settings
        val prompt = TranslationPlanning.prompt(global, own?.promptId)
        val spec = planning.spec(
            global, selected, chapter,
            listOf(
                name,
            ),
            from, to, own, prompt, false,
            nameUnit = name,
        ).stamped(matched.stamp)
            .let { if (isOn) apart(it) else it }
        val result = translator.translate(spec, TranslationCaller(consent, wanted))
        return (result as? ChapterTranslationResult.Translated)?.translations?.get(name)
            ?.takeIf { it.isNotBlank() && it != name }
    }

    private fun apart(spec: ChapterJobSpec): ChapterJobSpec = spec.copy(
        learnNames = false,
        epoch = spec.epoch + NAME_EPOCH,
        backup = spec.backup?.let(::apart),
    )

    private companion object {
        // In every unit key, so a name answered beside its text is never taken for one answered alone
        const val NAME_EPOCH = ":name"
    }
}
