package reikai.translate

import reikai.domain.library.StoredType
import reikai.translate.engine.EngineRole
import reikai.translate.engine.TranslationResult.ErrorCode

/**
 * One content type as the background queue and the translation actions reach it. An app-wide adapter, unlike a
 * [TranslationSubject], which is one chapter's run: the queue plans each entry through it, and the actions list,
 * switch on and locate that type's chapters through it, so neither restates a rule per type.
 */
interface QueueSubject {
    val type: StoredType

    /** Every role a chapter of this type may use, for asking before a tap queues one that may charge. */
    val roles: Set<EngineRole>

    /** Whether this type's chapters are offered for translating while translation is on. */
    val offered: Boolean

    /** What the runner does with [entry] under the settings now; translation's switch is checked before. */
    suspend fun plan(entry: QueueEntry): QueuePlan

    /** Turns translation on for each of [seriesIds] that would not translate. */
    suspend fun switchOn(seriesIds: Collection<Long>)

    /** Where each of [seriesIds]' translations are kept, by id. */
    suspend fun series(seriesIds: Collection<Long>): Map<Long, TranslatedSeries>

    /** [seriesIds]' chapters a Translate offers, split by whether they are on the device. */
    suspend fun chapters(seriesIds: Collection<Long>): Split

    /** Every chapter of [seriesIds], for deleting their translations. */
    suspend fun allChapters(seriesIds: Collection<Long>): List<PickedChapter>
}

/** A chapter a user picked, of the subject's type; [seriesId] is its own series, a merged member's included. */
data class PickedChapter(val id: Long, val seriesId: Long, val sourceOrder: Long, val name: String, val url: String)

class Split(val downloaded: List<PickedChapter>, val notDownloaded: List<PickedChapter>)

/** What the queue does with an entry under the settings now. */
sealed interface QueuePlan {
    /** Translated by [run] with the engines of [roles], whose charging holds an entry nobody asked for. */
    class Run(val roles: Set<EngineRole>, val run: suspend (TranslationCaller) -> ChapterOutcome) : QueuePlan

    /** Nothing to translate: the series is not translated, or the chapter is gone or in the target language. */
    data object Done : QueuePlan

    /** Not yet, for [reason]; kept and planned again at the next [TranslationQueue.wake]. */
    data class Held(val reason: HoldReason) : QueuePlan

    /** Failed for [code] before any part was read: a language model it needs could not be downloaded. */
    data class Failed(val code: ErrorCode) : QueuePlan
}

/** What the queue does with a chapter planned to show as its original, [status]: wait on a model, fail, or end. */
internal fun skippedPlan(status: TranslationStatus): QueuePlan =
    when ((status as? TranslationStatus.Original)?.reason) {
        TranslationStatus.Reason.DOWNLOADING -> QueuePlan.Held(HoldReason.MODELS)
        TranslationStatus.Reason.LANGUAGE_MODEL_FAILED -> QueuePlan.Failed(ErrorCode.MODEL_DOWNLOAD_FAILED)
        else -> QueuePlan.Done
    }

/** How a chapter's run ended in the queue. */
sealed interface ChapterOutcome {
    data object Done : ChapterOutcome

    /** Stopped short: paused, taken off the queue, or its settings changed. */
    data object Stopped : ChapterOutcome

    /** Answered under settings changed meanwhile and not stored. */
    data object SettingsChanged : ChapterOutcome

    /** Not translated whole, for [code] when the engine said; null when pages were left with no reason. */
    data class Failed(val code: ErrorCode?) : ChapterOutcome
}

/** Why a queued chapter waits. */
enum class HoldReason {
    /** Translation is switched off. */
    OFF,

    /** An engine it uses charges, and nobody asked for it. */
    CHARGES,

    /** A language model or the page models are still on their way. */
    MODELS,
}
