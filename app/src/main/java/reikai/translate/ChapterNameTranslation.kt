package reikai.translate

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.lang.Hash
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.TranslationPreferences
import reikai.translate.ChapterTranslationService.Companion.engineLanguage
import reikai.translate.ChapterTranslationService.Companion.sameLanguage
import reikai.translate.engine.NameContract
import reikai.translate.engine.TranslationResult

/**
 * A chapter's name translated in a request of its own, as a manga chapter's always is and a novel chapter's with
 * Translate chapter names separately on. With that on, no names are asked for, since with them some models keep a
 * title that is also the chapter's heading as it was, and the name is keyed apart, so one kept so is asked again.
 * What a name is asked under, and which names are asked for at all, is the same for a chapter list ([ChapterListNames]).
 */
@Inject
@SingleIn(AppScope::class)
class ChapterNameTranslation(
    private val preferences: TranslationPreferences,
    private val planning: TranslationPlanning,
    private val seriesSettings: SeriesTranslationSettings,
    private val translator: ChapterTranslator,
    private val storage: TranslationStorage,
    private val language: LanguageDetector,
) {
    val isOn: Boolean get() = preferences.translateChapterNames().get()

    /** [chapter]'s name from [from] into [to] as far as [caller] agreed to pay, while it wants it; null when not. */
    suspend fun translate(
        chapter: TranslatedChapter,
        from: String,
        to: String,
        caller: TranslationCaller,
    ): String? {
        val engine = planning.global().engine?.engine ?: return null
        val name = chapter.nameLine
        if (name.isBlank() || sameLanguage(from, to)) return null
        if (TranslationPlanning.notReady(engine, from, to) != null) return null
        val spec = specs(listOf(chapter), from, to)?.single() ?: return null
        val tap = (caller.consent as? Consent.Agreed)?.tap
        // A reader runs a chapter many times under one tap, and a name no engine answered is stored nowhere
        val asked = "${storage.session().placeOf(chapter)}|${spec.jobKey}"
        // One with nothing to translate is asked of no engine, but one kept before still reads as it was answered
        val settled =
            labelOf(spec) != null || toTranslate(listOf(spec)).isEmpty() || (tap != null && asked in tap.unanswered)
        val result = translator.translate(spec, if (settled) caller.with(Consent.KeptOnly) else caller)
        if (result is ChapterTranslationResult.Original && (result.wasAsked || name in result.translations)) {
            tap?.unanswered?.add(asked)
        }
        return shown(name, result.translations[name]) ?: written(spec)
    }

    // Filed by what it was asked, or a chapter its source renames would keep its old number. Not where a file cannot be
    // read, as that may hold a name bought
    private suspend fun written(spec: ChapterJobSpec): String? {
        val label = labelOf(spec) ?: return null
        val session = storage.session()
        val names = session.names(listOf(spec.chapter), spec.to)?.takeIf { it.isWhole } ?: return null
        if (keptApart(spec, names) != Kept.None) return null
        session.writeNames(mapOf(spec.chapter to foundAs(spec, label, names)), spec.to, spec.stamp)
        return label
    }

    /**
     * What each of [chapters], all of one series, asks its name under; null while translation is off, or while the
     * folder's old epochs, which a name may be kept under, cannot be read.
     */
    suspend fun specs(chapters: List<TranslatedChapter>, from: String, to: String): List<ChapterJobSpec>? {
        val first = chapters.firstOrNull() ?: return emptyList()
        val global = planning.global()
        if (!global.isOn) return null
        val matched = seriesSettings.matched(first.owner, storage::planStamp) as? SeriesTranslationSettings.Matched.Read
            ?: return null
        val own = matched.settings
        val prompt = TranslationPlanning.prompt(global, own?.promptId)
        // The glossary read once for all of them; what is a chapter's own is where its answers were keyed
        val spec = planning.spec(
            global, global.readsAs, first, listOf(first.nameLine),
            from, to, own, prompt, false,
            legacy = matched.legacy,
        ).stamped(matched.stamp)
        return chapters.map { chapter -> spec.of(chapter, matched.legacy).let { if (isOn) apart(it) else it } }
    }

    private fun ChapterJobSpec.of(chapter: TranslatedChapter, legacy: SeriesEpochs): ChapterJobSpec = copy(
        chapter = chapter,
        units = listOf(chapter.nameLine),
        isName = true,
        legacyEpoch = SeriesTranslationSettings.legacyEpochOf(legacy, chapter.chapterUrl),
        keyedAs = legacy.keyedAs[chapter.chapterUrl],
        backup = backup?.of(chapter, legacy),
    )

    /**
     * Those of [specs] whose name an engine is to be asked for: all but one already in the reading language, by its
     * script and by what its words are identified as. One with a letter of its source's own script is taken for the
     * source's, as identifying a name costs about 6 ms on a low-end phone; so each wording is identified once, whatever
     * its numbers.
     */
    suspend fun toTranslate(specs: List<ChapterJobSpec>): List<ChapterJobSpec> {
        val read = mutableMapOf<String, Boolean>()
        return specs.filter { spec ->
            val name = spec.chapter.nameLine
            !nothingToTranslate(name, spec.to) &&
                !read.getOrPut(name.filterNot(Char::isDigit)) { language.reads(name, spec.from, spec.to) }
        }
    }

    /** What is kept of a name outside the names files. */
    sealed interface Kept {
        data class Held(val answer: String) : Kept

        data object None : Kept

        /** Its chapter's file cannot be read. */
        data object Unknown : Kept
    }

    /**
     * What [spec]'s chapter keeps of its name wherever it was kept before: its own file and the cache, asked for with
     * Translate chapter names separately as it is now or as it is not. [names] is what the names files held, read once
     * for all the names of a request.
     */
    suspend fun keptApart(spec: ChapterJobSpec, names: KeptNames): Kept {
        val name = spec.chapter.nameLine
        storage.session().read(spec.chapter, spec.to) ?: return Kept.Unknown
        listOf(spec, otherWay(spec)).forEach { way ->
            val answer = translator.kept(way, names)[name]
            if (answer != null && (answer != name || way === spec)) return Kept.Held(answer)
        }
        return Kept.None
    }

    // Its old keys held the setting too, so those are looked up the one way
    private fun otherWay(spec: ChapterJobSpec): ChapterJobSpec =
        spec.copy(alone = !spec.alone, legacyEpoch = null, backup = spec.backup?.let(::otherWay))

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

        /**
         * What a [name] is asked, whoever asks it of whatever engine ([NameAnswer.asked]): its text and the user's own
         * [terms] in it, which have to reach its answer. A learned one is left out, as it is of the keys.
         */
        fun askedOf(name: String, terms: List<GlossaryTerm>): String {
            val own = GlossarySwap.listed(listOf(name), terms.filter { it.isUsers }).sortedBy { it.first }
            return Hash.sha256(name + own.joinToString("") { (source, target) -> "\u0000$source\u0001$target" })
        }

        /** [answer] to a chapter's [name] as it is shown, null where it translates nothing: blank, or the name again. */
        fun shown(name: String, answer: String?): String? =
            answer?.takeIf { it.isNotBlank() && !NameContract.isSame(name, it) }

        /** Whether [name] is left as it is in [to]: no letters to translate, or into English no more than its own label. */
        fun nothingToTranslate(name: String, to: String): Boolean =
            name.codePoints().noneMatch(Character::isLetter) ||
                (sameLanguage(to, "en") && ENGLISH_LABEL.matches(name))

        /**
         * [spec]'s name with an [answer] found outside the names files or written by the app, to be filed beside [names]:
         * as old as still counts there, so one bought since on another device wins once its file is here.
         */
        fun foundAs(spec: ChapterJobSpec, answer: String, names: KeptNames?): NameAnswer {
            val name = spec.chapter.nameLine
            val asked = askedOf(name, spec.terms)
            val id = spec.chapter.chapterId
            val at = maxOf(names?.since?.get(id) ?: 0, names?.own?.get(id)?.get(asked) ?: 0)
            return NameAnswer(asked, answer, ChapterTranslator.unitKey(spec, name), at, apart = true)
        }

        /** [spec]'s name written by the app, null where it is more than its number or a name the user set is in it. */
        fun labelOf(spec: ChapterJobSpec): String? {
            val name = spec.chapter.nameLine
            return label(name, spec.to)
                ?.takeIf { GlossarySwap.listed(listOf(name), spec.terms.filter { it.isUsers }).isEmpty() }
        }

        /** [name] into English where it is only a number with its unit, as `2화` or `第1巻 第3話`, null for any other. */
        fun label(name: String, to: String): String? {
            // Without its spaces, or in usual digits, two numbers would read as one
            if (SPACED_NUMBERS.containsMatchIn(name) ||
                name.any { it.category == CharCategory.OTHER_NUMBER }
            ) {
                return null
            }
            val plain = TargetScripts.plain(name)
            if (!sameLanguage(to, "en") || !NUMBERED.matches(plain)) return null
            return UNIT.findAll(plain).joinToString(" ") { "${WORDS.getValue(it.groupValues[2])} ${it.groupValues[1]}" }
        }

        private val WORDS = mapOf(
            "화" to "Episode", "회" to "Episode", "話" to "Episode", "话" to "Episode", "回" to "Episode",
            "장" to "Chapter", "章" to "Chapter",
            "권" to "Volume", "巻" to "Volume", "卷" to "Volume",
            "부" to "Part", "部" to "Part",
        )
        private const val NUMBER = """(\d+(?:\.\d+)?)"""

        // 回, 章 and 部 count other things where nothing says which one this is
        private const val ONE = """(?:第?\d+(?:\.\d+)?[話话巻卷]|第\d+(?:\.\d+)?[回章部]|제?\d+(?:\.\d+)?[화회장권부])"""
        private val NUMBERED = Regex("$ONE+")
        private val SPACED_NUMBERS = Regex("""[\p{Nd}.．][\s\p{Z}]+[\p{Nd}.．]""")
        private val UNIT = Regex("$NUMBER(\\D)")

        private const val LABEL = """(?:chapter|ch|volume|vol|episode|ep|part)\.?\s*\d+(?:\.\d+)?"""
        private val ENGLISH_LABEL = Regex("$LABEL(?:,?\\s*$LABEL)*", RegexOption.IGNORE_CASE)
    }
}

/** Whether [text] of a series in [from] is already in [to], by its script and by what its words are identified as. */
internal suspend fun LanguageDetector.reads(text: String, from: String, to: String): Boolean =
    !TargetScripts.foreignTo(text, to) &&
        !TargetScripts.isWrittenIn(text, from) &&
        identify(text)?.let(::engineLanguage)?.let { sameLanguage(it, to) } == true
