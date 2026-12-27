package reikai.translate

import reikai.domain.library.StoredType
import reikai.domain.merge.EntryMergeManager
import reikai.domain.translate.TranslationSwitch
import reikai.translate.ChapterTranslationResult.Reason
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

    /** What the runner does with [entry] under the settings now; translation's switch is checked before. */
    suspend fun plan(entry: QueueEntry): QueuePlan

    /** Whether a series of this type that follows its type translates: the type's default, read now. */
    val translatesByDefault: Boolean

    /** Each of [seriesIds] as stored, once each; a series gone is absent. */
    suspend fun rows(seriesIds: Collection<Long>): List<SeriesRow>

    /** The name of each chapter of [seriesIds], by chapter id. */
    suspend fun chapterNames(seriesIds: Collection<Long>): Map<Long, String>

    /** Its type's merged series, which the queue screen lists each group of under one row. */
    val mergeManager: EntryMergeManager

    /** Sets [seriesId]'s own translate switch on. */
    suspend fun setTranslationOn(seriesId: Long)

    /**
     * Whether [seriesId], read now, translates: its own switch, else its type's default. One rule for both types; the
     * master switch is its callers', which check it first.
     */
    suspend fun translates(seriesId: Long): Boolean =
        rows(listOf(seriesId)).any { TranslationSwitch.translates(it.viewerFlags, translatesByDefault) }

    /** Whether a series with [viewerFlags] is shown as its original only because its type's default is off. */
    fun offByDefault(viewerFlags: Long): Boolean = TranslationSwitch.offByDefault(viewerFlags, translatesByDefault)

    /** Turns translation on for each of [seriesIds] that would not translate. */
    suspend fun switchOn(seriesIds: Collection<Long>) {
        val default = translatesByDefault
        rows(seriesIds).filter { !TranslationSwitch.translates(it.viewerFlags, default) }
            .forEach { setTranslationOn(it.series.series.rawId) }
    }

    /** Where each of [seriesIds]' translations are kept, by id. */
    suspend fun series(seriesIds: Collection<Long>): Map<Long, TranslatedSeries> =
        rows(seriesIds).associate { it.series.series.rawId to it.series }

    /** [seriesIds]' chapters a Translate offers, split by whether they are on the device. */
    suspend fun chapters(seriesIds: Collection<Long>): Split

    /** Every chapter of [seriesIds], for deleting their translations. */
    suspend fun allChapters(seriesIds: Collection<Long>): List<PickedChapter>

    /**
     * Each of [picked] as the reader opens it, which is what is queued and where its translation is kept: the copy on
     * the device, another source's when a merged row's own is not there; with no copy there, the one a
     * download fetches, itself unless its source is gone.
     */
    suspend fun translatedAs(picked: List<PickedChapter>): List<PickedChapter>

    /**
     * Those of [rows], chapter id to series id, the reader opens as [copyId], a chapter of [seriesId], now. Only a row of
     * its own merged series can be, so no other is looked up.
     */
    suspend fun readFromCopy(copyId: Long, seriesId: Long, rows: Map<Long, Long>): Set<Long> {
        val members = mergeManager.computeRelatedIds(seriesId)
        val own = if (members.size > 1) rows.filterValues { it in members } else emptyMap()
        if (own.isEmpty()) return emptySet()
        val picked = allChapters(own.values.distinct()).filter { it.id in own }
        return picked.zip(translatedAs(picked))
            .mapNotNullTo(HashSet()) { (row, copy) -> row.id.takeIf { copy.id == copyId } }
    }
}

/** A chapter a user picked, of the subject's type; [seriesId] is its own series, a merged member's included. */
data class PickedChapter(val id: Long, val seriesId: Long, val sourceOrder: Long, val name: String, val url: String)

class Split(val downloaded: List<PickedChapter>, val notDownloaded: List<PickedChapter>)

/**
 * The chapter [entry]'s [row] is read from: the copy [QueueSubject.translatedAs] names, as a row is
 * queued, loaded by [load]; the row itself when that is it or [entry] is for its [QueueEntry.ownCopy] alone, null when
 * the copy is gone.
 */
suspend fun <C> QueueSubject.readFrom(
    entry: QueueEntry,
    row: C,
    picked: PickedChapter,
    load: suspend (Long) -> C?,
): C? {
    if (entry.ownCopy) return row
    val copy = translatedAs(listOf(picked)).single()
    return if (copy.id == picked.id) row else load(copy.id)
}

/** Each of [seriesIds] to the series its merged group is listed as, its first library member; itself in none. */
suspend fun EntryMergeManager.listedAs(seriesIds: Collection<Long>): Map<Long, Long> =
    relatedIdsOf(seriesIds.distinct()).mapValues { it.value.first() }

/** What the queue does with an entry under the settings now. */
sealed interface QueuePlan {
    /**
     * Translated by [run] with the engines of [roles], whose charging holds an entry nobody asked for, unless
     * [isFinished], recorded translated whole before, when what is kept may still make it so for nothing. [unready] is
     * why nothing can translate it now, held or failed by it ([skippedState]) under the same exception. [key] is what
     * decides its answers ([standingKey]), and [keyNow] the one it would run under if planned again now, null where it
     * would not run; planning so records nothing and fetches nothing this plan prepared.
     */
    class Run(
        val roles: Set<EngineRole>,
        val key: String,
        val keyNow: suspend () -> String?,
        val isFinished: suspend () -> Boolean,
        val unready: TranslationStatus? = null,
        val run: suspend (TranslationCaller) -> ChapterOutcome,
    ) : QueuePlan

    /** The chapter is gone, so there is nothing to translate. */
    data object Gone : QueuePlan

    /** Not yet, for [reason]; kept and planned again at the next [TranslationQueue.wake]. */
    data class Held(val reason: HoldReason) : QueuePlan

    /**
     * Planned to show as its original, for [status], as the chapter's own plan says; the queue alone decides what
     * that means for an entry, so both types answer it alike.
     */
    data class Skipped(val status: TranslationStatus) : QueuePlan
}

/**
 * What decides the answers a run still has to ask for: [decided], its own key ([RunPlan.key]), and what that key leaves out:
 * the [backup] its text falls back on, so runs apart only by it share their parts, and [told], what its engine is told
 * without a kept answer being found by it. Compared alone, never stored.
 */
fun standingKey(decided: String, backup: ChapterJobSpec?, told: String = ""): String =
    (listOf(decided, told) + backup?.sentInputs.orEmpty()).joinToString("\u0000")

/** How a chapter's run ended in the queue. */
sealed interface ChapterOutcome {
    data object Done : ChapterOutcome

    /** Its chapter has no copy left to read, so it leaves uncounted, as one whose plan finds it gone. */
    data object Gone : ChapterOutcome

    /** Stopped short: paused, taken off the queue, or its settings changed. */
    data object Stopped : ChapterOutcome

    /** Answered under settings changed meanwhile and not stored. */
    data object SettingsChanged : ChapterOutcome

    /**
     * Not translated whole, for [code] when the engine said; null when pages were left with no reason. One left
     * [partlyBlank] is listed as that alone, as the reader shows it, whatever an engine beside the blanks said.
     */
    data class Failed(val code: ErrorCode?, val partlyBlank: Boolean = false) : ChapterOutcome
}

/**
 * How a queued chapter's run ends, one rule for both types: [parts] as the run left them, of the chapter's [expected],
 * with whether its caller still [wanted] it at the end.
 */
fun chapterOutcome(
    parts: Collection<PartResult>,
    expected: Int,
    wanted: Boolean,
): ChapterOutcome {
    // Whole is done whether or not the caller still wants it: a key typed after the last part must not hold a
    // finished chapter as charging
    val result = chapterResultOf(parts, expected) as? ChapterTranslationResult.Original ?: return ChapterOutcome.Done
    return when {
        result.reason == Reason.SETTINGS_CHANGED -> ChapterOutcome.SettingsChanged
        // Not asked means an engine no tap agreed to started charging: planned again, which holds it until a tap
        !wanted || result.reason == Reason.STOPPED || result.reason == Reason.NOT_ASKED -> ChapterOutcome.Stopped
        result.reason == Reason.INCOMPLETE -> ChapterOutcome.Failed(result.error, partlyBlank = true)
        // Unknown where the engine failed without a code; none for pages never reached, listed as pages missing
        else -> ChapterOutcome.Failed(
            result.error ?: ErrorCode.UNKNOWN.takeIf {
                parts.any { (it as? PartResult.Partial)?.reason == Reason.ENGINE_FAILED }
            },
        )
    }
}

/** Why a queued chapter waits. */
enum class HoldReason {
    /** Translation is switched off, or the series follows its type's default and that is off. */
    OFF,

    /** An engine it uses charges, and nobody asked for it. */
    CHARGES,

    /** A language model or the page models are still on their way. */
    MODELS,

    /** No engine is set up for what the chapter needs, such as one picked before its key is typed. */
    SETUP,
}

/** A series as the queue and its actions read it: where its translations are kept, its switch and its title. */
data class SeriesRow(val series: TranslatedSeries, val viewerFlags: Long, val title: String)
