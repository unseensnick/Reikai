package reikai.novel.translate

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import reikai.domain.novel.model.NovelChapter
import reikai.novel.content.NovelChapterContent

/** Whether a chapter's text was translated, and from what or why not, as the reader's translation line shows it. */
sealed interface TranslationStatus {
    /** Translation is off for the chapter, or its text is already in the target language. */
    data object Off : TranslationStatus

    data class Translated(val engine: String, val from: String) : TranslationStatus

    /** Shown as its original, for [reason]; never final, so a Retry or a settings change asks again. */
    data class Original(val reason: Reason) : TranslationStatus

    enum class Reason {
        /** The engine answered with an error. */
        ENGINE_FAILED,

        /** Nobody wanted the chapter any more before it was done. */
        STOPPED,

        /** The caller may not pay for engine calls (a capped read-ahead), so only what is stored is shown. */
        NOT_ASKED,

        /** Translation is on but no engine is set up. */
        NO_ENGINE,
    }
}

/** Shown as its original only because nobody paid or waited for it, so an explicit open asks again. */
val TranslationStatus.isReplaceable: Boolean
    get() = this is TranslationStatus.Original &&
        (reason == TranslationStatus.Reason.NOT_ASKED || reason == TranslationStatus.Reason.STOPPED)

/**
 * The step between [reikai.novel.content.NovelContentPipeline]'s prepare and finish that translates a chapter,
 * for the reader, read aloud and the background queue alike.
 */
interface NovelChapterTranslation {
    /** Emits when a setting that changes what [translate] gives changes. */
    val changes: Flow<Unit>

    /** Whether a read-ahead may translate every neighbour: true for an engine on the device, which costs nothing. */
    val readAheadIsFree: Boolean

    /**
     * [prepared] translated as the settings ask for [chapter], or as it is with why not. [mayTranslate] false
     * makes no engine call and serves what is stored; [wanted] turning false stops the chapter's job.
     */
    suspend fun translate(
        chapter: NovelChapter,
        prepared: NovelChapterContent,
        mayTranslate: Boolean,
        wanted: () -> Boolean,
    ): Translation

    data class Translation(val content: NovelChapterContent, val status: TranslationStatus)

    /** Translation that never translates, for a reader built without it. */
    object Off : NovelChapterTranslation {
        override val changes: Flow<Unit> = emptyFlow()
        override val readAheadIsFree = true

        override suspend fun translate(
            chapter: NovelChapter,
            prepared: NovelChapterContent,
            mayTranslate: Boolean,
            wanted: () -> Boolean,
        ) = Translation(prepared, TranslationStatus.Off)
    }
}
