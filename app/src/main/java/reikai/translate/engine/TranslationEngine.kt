// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), domain/.../translation/model/TranslationEngine.kt:
// the engine contract and its result codes, with a request object, a tag capability and learned names added.
package reikai.translate.engine

import logcat.LogPriority
import reikai.translate.ChapterTranslationService
import reikai.translate.TranslationSegments
import tachiyomi.core.common.util.system.logcat

/** A translation service. Engines receive plain strings only; the kernel owns what a chapter's markup becomes. */
interface TranslationEngine {
    val id: Long
    val name: String
    val requiresApiKey: Boolean

    /** On the device; an engine that is not is a network one, whose requests the shared HTTP layer paces. */
    val isOffline: Boolean

    /** How a unit's numbered tags travel through this engine. */
    val tags: TagHandling

    /**
     * One request of [request]'s texts, sent once: a text it left unanswered is null in the answer, and one it cannot
     * attribute to its texts is a [TranslationResult.ErrorCode.BAD_ANSWER]. Asking again, batching and keeping are
     * [reikai.translate.PaidRequests]', the only caller.
     */
    @EngineTransport
    suspend fun translate(request: TranslationRequest): TranslationResult

    /**
     * The most texts, and characters, one request may carry; [reikai.translate.PaidRequests] batches by them. Unbounded
     * only for an engine on the device; [NetworkTranslationEngine] makes each network engine set its own.
     */
    val batchCount: Int get() = Int.MAX_VALUE
    val batchChars: Int get() = Int.MAX_VALUE

    /** Whether [from] into [to] can be translated now; an engine with models to fetch starts fetching them. */
    suspend fun readiness(from: String, to: String): Readiness = Readiness.READY

    /** Whether [from] into [to] is a pair it can translate at all, which fetches nothing, unlike [readiness]. */
    suspend fun supports(from: String, to: String): Boolean = !(isOffline && from == ChapterTranslationService.AUTO)

    /** The engine and its model, as the part of a unit's cache key that a change of either misses by. */
    val cacheKey: String get() = id.toString()

    fun isConfigured(): Boolean = true

    /** Reads a user's prompt, the glossary listed in it, and can name what it met: the AI engines. */
    val takesPrompt: Boolean get() = false

    /** What Settings > Translation shows for this engine, read again as any translation setting changes. */
    fun settings(): List<EngineSetting> = emptyList()

    /** Where a credential this engine sends may sit, which decides whether it charges ([Spending.charges]). */
    val credentials: Credentials get() = Credentials.NONE

    /** Whether a request may cost the user money ([Spending.charges]). */
    val chargesPerUse: Boolean get() = Spending.charges(this)

    /** Whether this phone can run the engine at all; one that cannot is not offered. Asks the device, so off Main. */
    suspend fun isAvailable(): Boolean = true

    /**
     * The models the server offers that can translate, for an engine with an [EngineSetting.Model]; throws
     * [TranslationFailure] when it cannot be asked.
     */
    suspend fun models(): List<ListedModel> = emptyList()
}

enum class Readiness {
    READY,

    /** A model is being fetched; the engine says when the fetch ends ([EngineSelection.modelsChanged]). */
    DOWNLOADING,

    /**
     * A model's download failed; it is left alone for a while ([reikai.domain.reader.ChapterRetryCooldown]) unless
     * asked ([EngineSelection.retryModels]).
     */
    FAILED,

    /** The engine cannot translate this pair at all. */
    UNSUPPORTED,
}

/** How an engine carries the kernel's numbered tags. */
enum class TagHandling {
    /** Sent as written, with a rule in the request asking for them back (AI engines). */
    AS_WRITTEN,

    /** As XML elements, the text escaped (DeepL's tag handling). */
    XML,

    /** As HTML elements its HTML mode keeps (Google Cloud, LibreTranslate). */
    HTML,

    /** Not at all: every unit goes plain, through the kernel's run-matching fallback (ML Kit). */
    NONE,
}

/** A unit read before a batch, with its translation where it has one already, for an AI engine to read only. */
data class ContextUnit(val text: String, val translation: String? = null) {
    companion object {
        /** [unit] with [answer] where that is a translation the chapter would show ([TranslationSegments.accepts]). */
        fun of(unit: String, answer: String?) =
            ContextUnit(unit, answer?.takeIf { TranslationSegments.accepts(unit, it) })
    }
}

/**
 * One batch: [texts] in order, [context] the units just before them for an AI engine to read and not translate,
 * [prompt] the user's instruction for an AI engine, [terms] the glossary entries met in [texts], and whether to
 * ask for the proper names the batch meets.
 */
data class TranslationRequest(
    val texts: List<String>,
    val from: String,
    val to: String,
    val context: List<ContextUnit> = emptyList(),
    val prompt: String? = null,
    val terms: List<Pair<String, String>> = emptyList(),
    val learnNames: Boolean = false,
    /** [texts] are names of their own, which an engine that reads a prompt answers by the name ([NameContract]). */
    val byName: Boolean = false,
)

/** A proper name an AI engine met, as [source] spelling, its [target] spelling and its kind. */
data class LearnedName(val source: String, val target: String, val kind: String)

/** One request's answer, whole or failed; keeping what landed across several is [reikai.translate.PaidRequests]'. */
sealed interface TranslationResult {
    /** Every text asked, null for one the engine left unanswered (a model merging two sentences into one). */
    data class Success(
        val texts: List<String?>,
        val names: List<LearnedName> = emptyList(),
        /** What was wrong with an answer only part of which could be read, null for one read as it came. */
        val broken: Broken? = null,
    ) : TranslationResult

    /** Why only some of an answer's lines could be read: the rest are asked again, or not, as an unreadable answer is. */
    enum class Broken(val message: String) {
        MISQUOTED("The answer is no JSON"),
        CUT_OFF("The answer was cut off at its length cap"),
        MISCOUNTED("The answer holds another number of texts"),
    }

    data class Error(val message: String, val code: ErrorCode = ErrorCode.UNKNOWN) : TranslationResult

    enum class ErrorCode {
        UNKNOWN,
        NETWORK_ERROR,
        API_KEY_INVALID,
        API_KEY_MISSING,
        RATE_LIMITED,
        QUOTA_EXCEEDED,
        LANGUAGE_NOT_SUPPORTED,
        TEXT_TOO_LONG,
        SERVICE_UNAVAILABLE,
        BAD_ANSWER,

        /** The answer ran to its length cap, which on an engine that charges was paid for in full. */
        CUT_OFF,

        /** The model or its provider declined the content, where another model may answer it. */
        DECLINED,

        /** A language model the engine needs could not be downloaded. */
        MODEL_DOWNLOAD_FAILED,

        /** The storage folder could not be read, so what is kept there cannot be told and nothing is paid for again. */
        STORAGE_FAILED,

        /** The chapter opened with no pages to translate. */
        NO_PAGES,
        ;

        /** Whether the engine did answer, in words that could not be read. */
        val isUnreadable get() = this == BAD_ANSWER || this == CUT_OFF

        /** Whether the engine did answer, to no use: unreadable, or declining. An engine that charges was paid for it. */
        val isReply get() = isUnreadable || this == DECLINED

        /** Whether it may pass on its own; any other would fail the same way again. */
        val mayPass get() = this == NETWORK_ERROR || this == SERVICE_UNAVAILABLE
    }
}

/**
 * Whether answers [engine] just gave are its answers under [key], read before the request: an engine reads its settings
 * as it sends, so one changed meanwhile answered under another key, and storing them under [key] would serve them as
 * answers to settings they were never asked under.
 */
fun answeredUnder(engine: TranslationEngine, key: String): Boolean = engine.cacheKey == key

/** A request that failed in a way [TranslationResult.Error] reports. */
class TranslationFailure(message: String, val code: TranslationResult.ErrorCode) : Exception(message)

/**
 * Logs [e] as [what] failing: a [TranslationFailure] by its code, anything else by its kinds and where it was thrown.
 * Never a message, which can quote the key sent or the address asked, since logcat reaches the crash-log dump users
 * attach to bug reports.
 */
fun Any.logTranslationFailure(e: Throwable, what: () -> String) = if (e is TranslationFailure) {
    logcat(LogPriority.ERROR) { "${what()} (${e.code})" }
} else {
    logcat(LogPriority.ERROR) {
        val kinds = generateSequence(e) { it.cause }.take(CAUSES).joinToString(" from ") { it.javaClass.name }
        "${what()} ($kinds)" + e.stackTrace.joinToString("") { "\n\tat $it" }
    }
}

// A cause can lead back to itself
private const val CAUSES = 5
