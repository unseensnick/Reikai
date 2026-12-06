package reikai.novel.translate.engine

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import java.time.Instant

/** A model a server lists: [id] is what a request names, [name] what the picker shows. */
data class ListedModel(val id: String, val name: String = id)

/**
 * The models a `/models` answer lists that can translate, newest first where the server dates them. Reads the
 * OpenAI shape (`id`, `created`), Anthropic's (`display_name`, `created_at`), Gemini's (`models/` ids,
 * `display_name`) and OpenRouter's (`name`, `architecture.output_modalities`). Servers list speech, image and
 * embedding models beside the chat ones, and those can only fail a translation.
 */
fun listedModels(body: String): List<ListedModel> {
    val data = requireNotNull(engineJson.parseToJsonElement(body).jsonObject["data"] as? JsonArray) {
        "No models listed"
    }
    return data.mapNotNull { it as? JsonObject }
        .mapNotNull { model ->
            val id = model.text("id")?.removePrefix("models/") ?: return@mapNotNull null
            val outputs = (model["architecture"] as? JsonObject)?.get("output_modalities") as? JsonArray
            val textOnly = outputs?.all { (it as? JsonPrimitive)?.content == "text" } ?: !NOT_CHAT.containsMatchIn(id)
            if (!textOnly) return@mapNotNull null
            val created = (model["created"] as? JsonPrimitive)?.longOrNull
                ?: model.text("created_at")?.let { runCatching { Instant.parse(it).epochSecond }.getOrNull() }
            ListedModel(id, model.text("display_name") ?: model.text("name") ?: id) to (created ?: 0)
        }
        .sortedWith(compareByDescending<Pair<ListedModel, Long>> { it.second }.thenBy { it.first.id })
        .map { it.first }
}

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

// By name where a server says nothing of what a model outputs; matched as whole words of the id
private val NOT_CHAT = Regex(
    "(^|[-_/.])(tts|transcribe|whisper|audio|realtime|live|embedding|embed|moderation|image|dall|banana|lyria|" +
        "robotics|computer|search|aqa|genie|veo|imagen|sora|diarize|codex|deep-research|antigravity)($|[-_/.])",
)
