// Ported from Tsundoku (tsundoku d73638cd0, Apache-2.0), domain/.../translation/model/TranslationEngine.kt:
// the engine contract and its result codes, with a request object, a tag capability and learned names added.
package reikai.translate.engine

import logcat.LogPriority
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
    suspend fun translate(request: TranslationRequest): TranslationResult.Sent

    /**
     * The most texts, and characters, one request may carry; [reikai.translate.PaidRequests] batches by them. Unbounded
     * only for an engine on the device; [NetworkTranslationEngine] makes each network engine set its own.
     */
    val batchCount: Int get() = Int.MAX_VALUE
    val batchChars: Int get() = Int.MAX_VALUE

    /** Whether [from] into [to] can be translated now; an engine with models to fetch starts fetching them. */
    suspend fun readiness(from: String, to: String): Readiness = Readiness.READY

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

    /** Whether [models] can list the models the server offers, for picking one rather than typing it. */
    val listsModels: Boolean get() = false

    /** The models the server offers that can translate; throws [TranslationFailure] when it cannot be asked. */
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
data class ContextUnit(val text: String, val translation: String? = null)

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
)

/** A proper name an AI engine met, as [source] spelling, its [target] spelling and its kind. */
data class LearnedName(val source: String, val target: String, val kind: String)

sealed interface TranslationResult {
    /** One request's answer as an engine gives it, whole or failed: never [Partial], which only a call of several makes. */
    sealed interface Sent : TranslationResult

    /** Every text asked, null for one the engine left unanswered (a model merging two sentences into one). */
    data class Success(
        val texts: List<String?>,
        val names: List<LearnedName> = emptyList(),
    ) : Sent

    data class Error(val message: String, val code: ErrorCode = ErrorCode.UNKNOWN) : Sent

    /**
     * Of a call of several requests ([reikai.translate.PaidRequests.translate]), some texts answered, null for the rest:
     * those left unanswered (as in [Success]) and those [error] left, or nobody wanting them any more when it is null.
     */
    data class Partial(
        val texts: List<String?>,
        val error: Error?,
        val names: List<LearnedName> = emptyList(),
    ) : TranslationResult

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

        /** The model or its provider declined the content, where another model may answer it. */
        DECLINED,

        /** A language model the engine needs could not be downloaded. */
        MODEL_DOWNLOAD_FAILED,

        /** The storage folder could not be read, so what is kept there cannot be told and nothing is paid for again. */
        STORAGE_FAILED,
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
 * Logs [e] as [what] failing; a [TranslationFailure] by its code alone, since its message is the server's own text,
 * which can quote the key sent, and logcat reaches the crash-log dump users attach to bug reports.
 */
fun Any.logTranslationFailure(e: Throwable, what: () -> String) = if (e is TranslationFailure) {
    logcat(LogPriority.ERROR) { "${what()} (${e.code})" }
} else {
    logcat(LogPriority.ERROR, e, what)
}
