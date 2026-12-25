package reikai.translate

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationResult
import java.util.concurrent.ConcurrentHashMap

/**
 * What one chapter's questions were paid for to no use, kept beside its answers ([TranslationStorage.Session.spent]):
 * past the tap that paid and the app being killed, until the user taps the chapter again or its translation is deleted.
 * [place] is the chapter's own, put before each question by [TapRecord.at] and left out of what is kept.
 */
class SpentAnswers(
    private val place: String,
    to: String,
    kept: Map<String, Unusable>,
    /** Keeps more, false where nothing can be kept. */
    private val keep: suspend (Map<String, Unusable>) -> Boolean,
) {
    private val spent = ConcurrentHashMap(kept)
    private val end = endOf(to)

    /** [tap] as a run of the chapter asks it: refused what any tap before it paid for too. */
    fun over(tap: Tap): TapRecord = object : TapRecord by tap {
        override fun refusal(engine: TranslationEngine, question: String?, text: Boolean) =
            tap.refusal(engine, question, text) ?: question?.takeIf { placeOf(it) == place }?.let {
                spent[it.removePrefix(place)] ?: spent[end]
            }

        override suspend fun unusable(engine: TranslationEngine, questions: Map<String, Unusable>, text: Boolean) {
            tap.unusable(engine, questions, text)
            add(tap, questions.filterKeys { placeOf(it) == place }.mapKeys { it.key.removePrefix(place) })
        }
    }

    /** [tap]'s run came to the chapter's end, as [Tap.close] tells it. */
    suspend fun close(tap: Tap, error: TranslationResult.ErrorCode?) = add(tap, mapOf(end to closedBy(error)))

    // Not kept, it would be paid for again after a restart, so the tap pays for no more
    private suspend fun add(tap: Tap, answers: Map<String, Unusable>) {
        spent.putAll(answers)
        if (answers.isNotEmpty() && !withContext(NonCancellable) { keep(answers) }) tap.unstored = true
    }

    @Serializable
    private data class Saved(val code: String? = null, val message: String = "", val reply: String? = null)

    companion object {
        /** What every row's key starts with, apart from any answer's. */
        const val ROWS = "spent|"

        /** What closes the whole chapter in the language [to], beside its questions. */
        fun endOf(to: String) = "\u0000end\u0000$to"

        fun rowKey(chapter: ChapterKey, question: String) = "$ROWS${chapter.type}|${chapter.chapterId}|$question"

        /** The question of [rowKey], whichever chapter it was made for, as a moved chapter keeps its rows. */
        fun questionOf(rowKey: String) = rowKey.split('|', limit = 4).last()

        fun rowOf(answer: Unusable) = Json.encodeToString(
            Saved.serializer(),
            Saved(answer.error?.code?.name, answer.error?.message.orEmpty(), answer.reply),
        )

        /** What [row] says, one that cannot be read as an answer of no use all the same: only a tap pays again. */
        fun answerOf(row: String): Unusable {
            val saved = runCatching { Json.decodeFromString(Saved.serializer(), row) }.getOrNull() ?: return Unusable()
            val code = saved.code?.let { name -> TranslationResult.ErrorCode.entries.firstOrNull { it.name == name } }
            return Unusable(code?.let { TranslationResult.Error(saved.message, it) }, saved.reply)
        }
    }
}

/** What refuses a chapter that came to its end short, [error] the first of what it was short of. */
internal fun closedBy(error: TranslationResult.ErrorCode?) =
    Unusable(error?.let { TranslationResult.Error("Answered to no use before", it) })
