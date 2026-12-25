package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import reikai.domain.translate.TranslationPreferences
import reikai.translate.engine.TranslationResult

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
        val name = chapter.nameLine
        if (!global.isOn || name.isBlank() || ChapterTranslationService.sameLanguage(from, to)) return null
        if (TranslationPlanning.notReady(selected.engine, from, to) != null) return null
        // A folder whose old epochs cannot be read may hold the name under them, so it is not paid for now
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
            legacy = matched.legacy,
        ).stamped(matched.stamp)
            .let { if (isOn) apart(it) else it }
        val tap = (consent as? Consent.Agreed)?.tap
        // A reader runs a chapter many times under one tap, and a name no engine answered is stored nowhere
        val asked = "${storage.session().placeOf(chapter)}|${spec.jobKey}"
        // One with nothing to translate is asked of no engine, but one kept before still reads as it was answered
        val settled = nothingToTranslate(name, to) || (tap != null && asked in tap.unanswered)
        val now = if (settled) Consent.KeptOnly else consent
        val result = translator.translate(spec, TranslationCaller(now, wanted = wanted))
        if (result is ChapterTranslationResult.Original && (result.wasAsked || name in result.translations)) {
            tap?.unanswered?.add(asked)
        }
        return shown(name, result.translations[name])
    }

    // Asked, and by the backup too where there is one: a run stopped or not agreed to, or a folder that cannot be read,
    // may have sent nothing. One answered but kept nowhere, as the phone is full, was asked too
    private val ChapterTranslationResult.Original.wasAsked
        get() = reason == ChapterTranslationResult.Reason.INCOMPLETE ||
            (
                reason == ChapterTranslationResult.Reason.ENGINE_FAILED &&
                    error != TranslationResult.ErrorCode.STORAGE_FAILED
                )

    private fun apart(spec: ChapterJobSpec): ChapterJobSpec = spec.copy(
        learnNames = false,
        alone = true,
        legacyEpoch = spec.legacyEpoch?.let { it + NAME_EPOCH },
        backup = spec.backup?.let(::apart),
    )

    companion object {
        // In the old keys' epoch, which keyed a name answered alone apart from one answered beside its text
        private const val NAME_EPOCH = ":name"

        /** [answer] to a chapter's [name] as it is shown, null where it translates nothing: blank, or the name again. */
        fun shown(name: String, answer: String?): String? = answer?.takeIf { it.isNotBlank() && it != name }

        /** Whether [name] is left as it is in [to]: no letters to translate, or into English no more than its own label. */
        fun nothingToTranslate(name: String, to: String): Boolean =
            name.codePoints().noneMatch(Character::isLetter) ||
                (ChapterTranslationService.sameLanguage(to, "en") && ENGLISH_LABEL.matches(name))

        private const val LABEL = """(?:chapter|ch|volume|vol|episode|ep|part)\.?\s*\d+(?:\.\d+)?"""
        private val ENGLISH_LABEL = Regex("$LABEL(?:,?\\s*$LABEL)*", RegexOption.IGNORE_CASE)
    }
}
