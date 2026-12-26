package reikai.translate

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import reikai.domain.novel.model.NovelChapter
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.ImproveEnglish
import reikai.domain.translate.NameSpellings
import reikai.novel.content.NovelChapterContent
import reikai.translate.engine.TranslationResult

/** Whether a chapter's text was translated, and from what or why not, as the reader's translation line shows it. */
sealed interface TranslationStatus {
    /** Translation is switched off for the chapter: globally, for its type, or for its series. */
    data object Off : TranslationStatus

    /** Already in the target language and shown as written; whether an engine could improve it is the reader line's. */
    data object AsWritten : TranslationStatus

    /** Nothing in the chapter to translate, such as a chapter of pictures only. */
    data object NoText : TranslationStatus

    /**
     * Translated by [engine] from [from] into [to], the language read aloud speaks it in, but for the [spots] its pages
     * leave as drawn ([reikai.translate.page.PageRegion.foundEmpty]); a novel has none.
     */
    data class Translated(
        val engine: String,
        val from: String,
        val to: String,
        val spots: Int = 0,
    ) : TranslationStatus

    /** Rewritten in its own language by Improve English, or a scanlation cleaned of its leftover original text. */
    data class Polished(val engine: String) : TranslationStatus

    /** Shown as its original, for [reason]; never final, so a Retry or a settings change asks again. [error] is why
     *  the engine failed, for [Reason.ENGINE_FAILED], null where it did not say. [mostlyIn] is the language most of its
     *  text is shown translated into, null while most of it is the original, and [partly] whether any of its words are
     *  shown translated, [barely] where too few to say it was begun, as stock lines another chapter had answered. */
    data class Original(
        val reason: Reason,
        val error: TranslationResult.ErrorCode? = null,
        val mostlyIn: String? = null,
        val partly: Boolean = false,
        val barely: Boolean = false,
    ) : TranslationStatus

    enum class Reason {
        /** The engine answered with an error. */
        ENGINE_FAILED,

        /** Nobody wanted the chapter any more before it was done. */
        STOPPED,

        /** The caller may not pay for engine calls (a capped read-ahead), so only what is stored is shown. */
        NOT_ASKED,

        /** [NOT_ASKED], while a manga's kept pages are looked up: none is known to be missing, so nothing is said yet. */
        CHECKING,

        /** Translation is on but no engine is set up. */
        NO_ENGINE,

        /** The engine's model for a language is being fetched; the chapter is translated once it lands. */
        DOWNLOADING,

        /** The manga page models are not on the device and no download is fetching them. */
        MODELS_MISSING,

        /** The manga page models' download failed. */
        MODELS_FAILED,

        /** An engine's language model could not be downloaded; it is fetched again on Retry. */
        LANGUAGE_MODEL_FAILED,

        /** The engine cannot translate between these two languages. */
        UNSUPPORTED_LANGUAGE,

        /** What reads the manga's pages cannot read their language, whatever the engine translates. */
        UNREADABLE_LANGUAGE,

        /** The engine left some paragraphs unanswered; the rest are shown translated. */
        INCOMPLETE,

        /** A manga page is drawn by the classic renderer, which shows no translated page; nothing is read for it. */
        CLASSIC_RENDERER,
    }
}

/** A chapter's language read from its text, where the build can (ML Kit's language identification). */
fun interface ChapterLanguage {
    /** [text]'s language as a tag, or null when it cannot tell. */
    suspend fun identify(text: String): String?
}

/** The language read aloud speaks a chapter in: its translation's, null for one that is mostly its original. */
val TranslationStatus.spokenLanguage: String?
    get() = when (this) {
        is TranslationStatus.Translated -> to
        is TranslationStatus.Original -> mostlyIn
        else -> null
    }?.takeIf { it.isNotEmpty() }

/** Shown as its original only because nobody paid, waited or had the model yet, so an explicit open asks again. */
val TranslationStatus.isReplaceable: Boolean
    get() = this is TranslationStatus.Original &&
        reason in REPLACEABLE

/**
 * Shown as its original as nobody agreed to pay, or wanted it to its end, so a tap translates it. Not a model not ready,
 * which a tap does not bring sooner.
 */
val TranslationStatus.waitsForTranslate: Boolean
    get() = this is TranslationStatus.Original &&
        (reason == TranslationStatus.Reason.NOT_ASKED || reason == TranslationStatus.Reason.STOPPED)

private val REPLACEABLE = setOf(
    TranslationStatus.Reason.NOT_ASKED,
    TranslationStatus.Reason.STOPPED,
    TranslationStatus.Reason.DOWNLOADING,
    // A model that failed may have landed since; an open asks again, as a Retry would
    TranslationStatus.Reason.LANGUAGE_MODEL_FAILED,
)

/**
 * The step between [reikai.novel.content.NovelContentPipeline]'s prepare and finish that translates a chapter,
 * for the reader, read aloud and the background queue alike.
 */
interface NovelChapterTranslation {
    /** Emits each change that may alter what [translate] gives, and the series it reaches. */
    val replans: Flow<Replan>

    /**
     * Whether a read-ahead may translate every neighbour: true for an engine on the device with none that charges behind
     * it, as whichever answers a chapter nobody opened must cost nothing.
     */
    val readAheadIsFree: Boolean

    /**
     * The engines that charge per use for a chapter, when only a chapter asked for on them is translated
     * ([AskedChapters]); null when none charges.
     */
    val payees: Payees? get() = null

    /**
     * Whether a tap made before on its series counts for [chapter], read as [status] ([AskedChapters.reached]): the
     * reader and read aloud come to a chapter alike.
     */
    suspend fun reached(asked: AskedChapters, chapter: NovelChapter, status: TranslationStatus): Boolean = false

    /** Whether [chapter] is recorded translated whole. */
    suspend fun isFinished(chapter: NovelChapter): Boolean = false

    /** What an ask to pay for a chapter shows, kept with it so a yes agrees to that alone; null when none charges. */
    val billing: Billing? get() = null

    /** Whether the reader shows each translated paragraph under its original; display only, so not in [replans]. */
    val bilingual: Boolean get() = false

    /** Emits when [bilingual] changes, so an open reader redraws without the queue taking it for new answers. */
    val bilingualChanges: Flow<Unit> get() = emptyFlow()

    /** How far [chapterId]'s translation has got while it runs, null when none is running. */
    fun progress(chapterId: Long): Flow<TranslationProgress?>

    /** Whether a novel with [viewerFlags] is translated: its own switch over the global one, shared by a merged series. */
    fun translates(viewerFlags: Long): Boolean

    /** [chapter]'s Improve English settings, for the reader's menu; null where none can be set. */
    suspend fun improveEnglish(chapter: NovelChapter): ImproveEnglish.Menu? = null

    /** Whether Improve English rewrites [chapter], its group or its novel ([scope]), null to follow the wider one. */
    suspend fun setImproveEnglish(chapter: NovelChapter, scope: ImproveEnglish.Scope, on: Boolean?) = Unit

    /**
     * [prepared] translated as the settings ask for [chapter], or as it is with why not. [consent] says what
     * may be spent, `Consent.KeptOnly` making no engine call and serving what is stored; [wanted] turning false stops the chapter's job.
     */
    suspend fun translate(
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        consent: Consent,
        wanted: () -> Boolean,
    ): Translation

    /**
     * [originals]`[N]` is the markup a stretch marked `data-rk-src="N"` in [content] was translated from; [title] the
     * chapter's name translated with it, null where it was not.
     */
    data class Translation(
        val content: NovelChapterContent,
        val status: TranslationStatus,
        val originals: List<String> = emptyList(),
        val title: String? = null,
        /** The names respelled in a chapter already in the target language, for a copy of it kept elsewhere. */
        val names: List<GlossaryTerm> = emptyList(),
        /** The spellings of the merged series [content] is shown in, for the same copy, after [names]. */
        val spellings: NameSpellings = NameSpellings(),
        /**
         * The engines whose answers [content] shows, joined as a status names them, which may be ones picked before; null
         * for a chapter shown as it was written, or where no name is known. [isPartly] tells whether any answer shows.
         */
        val answeredBy: String? = null,
        /** Whether [content] is rewritten in its own language, or partly so, rather than translated. */
        val isRewrite: Boolean = false,
    ) {
        /** Whether [content] shows some of its lines translated, short of whole. */
        val isPartly get() = (status as? TranslationStatus.Original)?.partly == true

        /**
         * This with each original above its translation, the reader's bilingual view and an export of both alike, marked
         * [originalClass]. Only a translation has any to show, a chapter partly translated its translated lines': a
         * rewrite is in the language it was written in, so its originals would repeat every paragraph.
         */
        fun withOriginals(originalClass: String? = null): Translation {
            val shows = status is TranslationStatus.Translated || (isPartly && !isRewrite)
            if (!shows || content.isPlainText) return this
            val text = TranslationSegments.withOriginals(content.text, originals, originalClass)
            return copy(content = content.copy(text = text))
        }
    }

    /** Translation that never translates, for a reader built without it. */
    object Off : NovelChapterTranslation {
        override val replans: Flow<Replan> = emptyFlow()
        override val readAheadIsFree = true

        override fun translates(viewerFlags: Long) = false

        override fun progress(chapterId: Long): Flow<TranslationProgress?> = flowOf(null)

        override suspend fun translate(
            chapter: NovelChapter,
            prepared: NovelChapterContent,
            consent: Consent,
            wanted: () -> Boolean,
        ) = Translation(prepared, TranslationStatus.Off)
    }
}
