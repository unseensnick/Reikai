package reikai.novel.host

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.contentOrNull
import logcat.LogPriority
import reikai.domain.entry.ChapterDetails
import reikai.domain.entry.SourceDetails
import tachiyomi.core.common.util.system.logcat

/**
 * Kotlin mirrors of the lnreader Plugin types (see refs/lnreader-plugins/src/types/plugin.ts).
 * Only the surface the host needs is modelled; rare fields stay JsonElement so a stricter model
 * can be added later without touching the bridge.
 */

@Serializable
data class LnPluginInfo(
    val id: String,
    val name: String,
    val version: String? = null,
    val site: String? = null,
    val lang: String? = null,
    val iconUrl: String? = null,
    /** Raw plugin.filters schema. Pass-through; the host does not interpret it. */
    val filters: JsonObject? = null,
    /** Raw plugin.pluginSettings schema (per-plugin config). Pass-through; rendered by the settings UI. */
    val pluginSettings: JsonObject? = null,
    /** The headers the plugin asks its images be fetched with (lnreader's `imageRequestInit`). Raw, so a
     *  malformed value drops that header rather than failing the whole load. */
    val imageHeaders: JsonObject? = null,
    /**
     * The plugin reads lnreader's `showLatestNovels` option, so it can serve a Latest listing. Not a
     * field the plugin declares: the format has none, so the host derives it from the plugin source
     * and fills it in after decoding. Decoded as false, which is why the loader must set it.
     */
    val supportsLatest: Boolean = false,
    /** The plugin declares lnreader's `webStorageUtilized`, asking for the site's browser storage. */
    val webStorageUtilized: Boolean = false,
    /** The plugin defines lnreader's `getFilterSuggestions`. */
    val filterSuggestions: Boolean = false,
    /** The plugin defines lnreader's `parsePage`. Without it every novel is a single page. */
    val paged: Boolean = true,
)

/**
 * Envelope produced by headless.js's `callMethod`. Either [value] (success) or [error] (failure)
 * will be present.
 */
@Serializable
data class LnCallResult(
    val ok: Boolean,
    val value: JsonElement? = null,
    val error: String? = null,
    val stack: String? = null,
)

/**
 * The frames of a plugin error's [stack] for the log, so two bugs in one plugin can be told apart. QuickJS leaves
 * the message out of a stack, but a plugin can write its own, so a line without a frame's shape is dropped. ASCII
 * only, since Android's \w takes any script and so a novel's title.
 */
internal fun pluginFrames(stack: String?): String =
    stack.orEmpty().lineSequence().filter(FRAME::matches).take(MAX_FRAMES).joinToString("") { "\n\t" + it.trim() }

private val FRAME = Regex("""\s*at [A-Za-z0-9_$.<>]{1,60}( \((native|[A-Za-z0-9_./<>-]{1,60}(:\d+){1,2})\))?""")
private const val MAX_FRAMES = 12

/**
 * The values of a plugin's `getFilterSuggestions` answer, the first [FILTER_SUGGESTION_LIMIT] usable ones. The
 * value is what a MultiText filter stores and shows, so an option's label goes unused. Anything off-spec reads as
 * no suggestions rather than a failure, so a plugin's odd answer never slows the lookup's retries.
 */
internal fun filterSuggestionsOf(raw: JsonElement): List<String> =
    (raw as? JsonArray).orEmpty().asSequence()
        .mapNotNull { option ->
            ((option as? JsonObject)?.get("value") as? JsonPrimitive)
                ?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
        }
        .take(FILTER_SUGGESTION_LIMIT)
        .toList()

/** As many as LNReader shows. */
private const val FILTER_SUGGESTION_LIMIT = 6

@Serializable
data class NovelItem(
    val name: String,
    val path: String,
    val cover: String? = null,
)

@Serializable
data class ChapterItem(
    val name: String,
    val path: String,
    val releaseTime: String? = null,
    val chapterNumber: Double? = null,
    val page: String? = null,
    /** The chapter's translation group. A plugin may name several, joined as LNReader joins them. */
    @Serializable(with = ScanlatorSerializer::class)
    val scanlator: String? = null,
    /** The original array, before joining for display and existing per-group translation settings. */
    val scanlators: List<String> = emptyList(),
    /** Told by an Android extension on API 1.7, never by a plugin's answer. */
    @Transient val language: String? = null,
    @Transient val details: ChapterDetails = ChapterDetails.NONE,
)

// LNReader's ChapterQueries rule for `string | string[]`: an array is `filter(Boolean).join(', ')`. Any
// other shape reads as no group, so an off-spec field cannot fail the whole chapter list.
private object ScanlatorSerializer : JsonTransformingSerializer<String>(String.serializer()) {
    override fun transformDeserialize(element: JsonElement): JsonElement = when (element) {
        is JsonPrimitive -> element
        is JsonArray -> JsonPrimitive(
            element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.ifEmpty { null } }.joinToString(", "),
        )
        else -> JsonPrimitive("")
    }
}

/**
 * A plugin's list, decoded one item at a time so one item without a usable path drops alone instead of
 * failing the whole listing or chapter list, as LNReader tolerates it. [fill] repairs an item before it is decoded.
 */
internal open class TolerantListSerializer<T>(
    private val element: KSerializer<T>,
    private val fill: (index: Int, item: JsonObject) -> JsonObject,
) : KSerializer<List<T>> {
    private val strict = ListSerializer(element)
    override val descriptor: SerialDescriptor = strict.descriptor

    override fun serialize(encoder: Encoder, value: List<T>) = strict.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<T> {
        val json = decoder as? JsonDecoder ?: return strict.deserialize(decoder)
        val items = json.json.decodeFromJsonElement(JsonArray.serializer(), json.decodeJsonElement())
        val kept = items.mapIndexedNotNull { index, item ->
            val path = ((item as? JsonObject)?.get("path") as? JsonPrimitive)?.contentOrNull
            if (path.isNullOrBlank()) return@mapIndexedNotNull null
            runCatching { json.json.decodeFromJsonElement(element, fill(index, item as JsonObject)) }.getOrNull()
        }
        if (kept.size < items.size) {
            logcat(LogPriority.WARN) { "dropped ${items.size - kept.size} malformed plugin items" }
            return PartialPluginList(kept)
        }
        return kept
    }
}

// Keep usable chapters for reading. A filtered list cannot establish that an older chapter is gone.
private class PartialPluginList<T>(private val items: List<T>) : AbstractList<T>() {
    override val size get() = items.size
    override fun get(index: Int) = items[index]
}

internal val List<ChapterItem>.isPartialListing: Boolean get() = this is PartialPluginList<*>

/** `map` for a plugin's chapters, keeping [isPartialListing]. */
internal fun List<ChapterItem>.mapListing(transform: (ChapterItem) -> ChapterItem): List<ChapterItem> =
    map(transform).let { if (isPartialListing) PartialPluginList(it) else it }

internal object NovelItemsSerializer : TolerantListSerializer<NovelItem>(NovelItem.serializer(), { _, item -> item })

// LNReader's insertChapters names a nameless chapter by its place in the list the plugin returned.
internal object ChapterItemsSerializer : TolerantListSerializer<ChapterItem>(
    ChapterItem.serializer(),
    { index, item ->
        val name = (item["name"] as? JsonPrimitive)?.contentOrNull
        val groups = item["scanlator"] as? JsonArray
        if (name.isNullOrBlank() || groups != null || "scanlators" in item) {
            val fields = item.toMutableMap()
            if (name.isNullOrBlank()) fields["name"] = JsonPrimitive("Chapter ${index + 1}")
            // Only the plugin's singular field is part of the contract. Preserve its array separately.
            fields.remove("scanlators")
            if (groups != null) {
                val names = groups.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                fields["scanlators"] = JsonArray(names.map { JsonPrimitive(it) })
            }
            JsonObject(fields)
        } else {
            item
        }
    },
)

@Serializable
data class SourceNovel(
    val path: String,
    val name: String? = null,
    val cover: String? = null,
    val genres: String? = null,
    val summary: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val status: String? = null,
    @Serializable(with = ChapterItemsSerializer::class)
    val chapters: List<ChapterItem>? = null,
    /**
     * Number of pages the source spans for this novel. Most novels are single-page (default 1);
     * paged sources like Royal Road volumes return >1 so the update loop knows to fan out across
     * `parsePage` until it reaches `totalPages`. Mirrors lnreader's `SourceNovel.totalPages`.
     */
    val totalPages: Int = 1,
    /** Told by an Android extension on API 1.7. Not read from a plugin's answer. */
    @Transient val details: SourceDetails = SourceDetails.NONE,
)

/**
 * Result of lnreader's `Plugin.parsePage(novelPath, page)`: just the chapter list for one page of a
 * paged source. Decoded separately from [SourceNovel] because the plugin returns only `{ chapters }`
 * (no path/metadata).
 */
@Serializable
data class SourcePage(
    @Serializable(with = ChapterItemsSerializer::class)
    val chapters: List<ChapterItem>? = null,
)
