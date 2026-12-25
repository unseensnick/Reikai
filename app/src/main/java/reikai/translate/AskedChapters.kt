package reikai.translate

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import reikai.domain.library.StoredType

/**
 * The chapters of [type] a reader may pay to translate, for manga and novels alike, each on the engine a tap agreed
 * to: an engine that charges per use translates only those, never on open, ahead or in the background, and a tap on
 * one engine is no permission to pay another. A tap is one made in any reader or on read aloud since the app started,
 * recorded for the engines [payees] names then (each bound to its account and model), or one that queued the chapter
 * while the queue still holds it ([queued], [TranslationQueue.asked]); the reader reads the queue's asks, never the
 * reverse. A tap pays for its chapter once: translated whole, or its translation deleted, it is over ([TranslationTaps]).
 */
class AskedChapters(
    private val type: StoredType,
    private val queued: StateFlow<Map<ChapterKey, TapAsk>>,
    /** The engines that would charge for a chapter of [type] now, null when none would. */
    private val payees: () -> Payees?,
    private val taps: TranslationTaps,
) {
    // A tap while nothing charges agrees to no engine, and leaves one agreed to before as it was. [agreed] is what an ask
    // that named engines was made with, since they may have changed while it waited
    fun ask(chapterId: Long, agreed: Payees? = payees()) {
        agreed?.let { taps.ask(ChapterKey(type, chapterId), it) }
    }

    /**
     * One tap on [chapter] that counts for [more] chapters of [series] after it too, each as a reader reaches it
     * ([reached]). It writes a file, so it is made off the main thread, as [reached] is. False where the file could not
     * be written, when the tap is [chapter]'s alone.
     */
    fun askAhead(chapter: TranslatedChapter, series: Set<String>, agreed: Payees, more: Int): Boolean =
        taps.askAhead(chapter, series, agreed, more)

    /** Whether a tap on its series may count for [chapterId], for a reader to ask [reached] once it is read. */
    fun mayReach(chapterId: Long) = taps.mayCount(ChapterKey(type, chapterId))

    /**
     * Whether a tap made before on its series counts for [chapter], which a reader came to and found waiting for
     * Translate: it is then asked for as by a tap of its own. One recorded translated whole, whatever it lacks now, or
     * paid for before to no use ([isSettled]) is never counted.
     */
    suspend fun reached(chapter: TranslatedChapter, isSettled: suspend () -> Boolean): Boolean {
        restore()
        return mayReach(chapter.chapterId) && !isSettled() && taps.count(chapter, payees())
    }

    /** Reads the taps saved for chapters to come, and ends those on engines other than the ones that charge now. */
    fun restore() {
        val now = payees()
        // Off, nothing is asked at all, which is no other engine
        if (now != TranslationPlanning.PAYEES_WHILE_OFF) taps.restore(type, now)
    }

    /** How many more chapters of [series] a tap counts for. */
    fun left(series: String) = taps.left(type, series)

    /** Ends the tap that counts for chapters of [series] to come, but for the one [onScreen] ([TranslationTaps.stop]). */
    fun stop(series: String, onScreen: Long?) = taps.stop(type, series, onScreen)

    /** Takes back a reader's own tap on [chapterId], whose translation it paid for is gone; only another pays anew. */
    fun withdraw(chapterId: Long) {
        taps.withdraw(ChapterKey(type, chapterId))
    }

    /** Ends what a tap made for chapters to come pays of [chapterId] ([TranslationTaps.endAhead]). */
    fun endAhead(chapterId: Long) = taps.endAhead(ChapterKey(type, chapterId))

    /** Whether [chapterId] may be sent to the engine: always while nothing charges, else only to the one agreed to. */
    fun mayTranslate(chapterId: Long, needed: Payees?) =
        pays(standing(chapterId), needed) || pays(queued.value[ChapterKey(type, chapterId)], needed)

    // Whether [ask] covers a run started now: one that paid for what nothing could keep pays for no other
    private fun pays(ask: TapAsk?, needed: Payees?) = TranslationPlanning.covers(ask?.payees, needed) &&
        (needed == null || ask?.tap?.unstored != true)

    /**
     * Whether [chapterId], shown as [status], is to be read again by itself: it only waits for Translate, and may be sent
     * now, as a tap came since or nothing charges.
     */
    fun reopens(chapterId: Long, status: TranslationStatus) =
        status.waitsForTranslate && mayTranslate(chapterId, payees())

    /** The moment a run about to be planned is bound to, for its [consent]. */
    fun now(): Long = taps.now()

    /**
     * What a run of [chapterId] may spend: nothing beyond what is kept while [needed] is not agreed to now, else the
     * engines a reader's tap and the queue's agreed to, read again at each request. It ends for good once the chapter is
     * translated whole or its translation deleted after [planned], a tap made since paying only for a run planned since,
     * or once its tap paid for an answer nothing could keep ([Tap.unstored]).
     */
    fun consent(chapterId: Long, needed: Payees?, planned: Long = now()): Consent {
        val key = ChapterKey(type, chapterId)
        fun under(tap: Tap?, ask: () -> TapAsk?) = Consent.Agreed(tap) {
            ask()?.payees.takeUnless { tap?.unstored == true || taps.isOverSince(key, planned) }
        }
        val own = standing(chapterId)
        val queue = queued.value[key]
        // The ask that covered the plan, read again at each request; two asks are never added up into one
        return when {
            needed != null && taps.isOverSince(key, planned) -> Consent.KeptOnly
            pays(own, needed) -> under(own?.tap) { standing(chapterId) }
            pays(queue, needed) -> under(queue?.tap) { queued.value[key] }
            else -> Consent.KeptOnly
        }
    }

    private fun standing(chapterId: Long) = taps.standing(ChapterKey(type, chapterId))

    /** Each chapter a tap queued, or agreed anew for, since this was collected, for a reader to plan it again. */
    val queuedAsks: Flow<Long> = flow {
        var before = own(queued.value)
        queued.collect { all ->
            val now = own(all)
            now.filter { (id, ask) -> before[id] != ask }.keys.forEach { emit(it) }
            before = now
        }
    }

    private fun own(asks: Map<ChapterKey, TapAsk>) =
        asks.filterKeys { it.type == type }.mapKeys { (key, _) -> key.chapterId }
}
