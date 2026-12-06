package reikai.novel.translate.engine

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class ListedModelTest {

    @ParameterizedTest(name = "{0} {1} -> kept {2}")
    @CsvSource(
        "gpt-5.4-mini, , true",
        "gpt-4o-mini-tts, , false",
        "text-embedding-3-small, , false",
        "gemini-3.8-live, , false",
        "gpt-image-2, , false",
        "whisper-1, , false",
        // a word inside another is not a match
        "olive-7b, , true",
        // OpenRouter says what a model outputs, which settles it over the name
        "google/gemini-image-preview, text, true",
        "openai/gpt-5.4-mini, text image, false",
    )
    fun `only models that answer in text are listed`(id: String, outputs: String?, kept: Boolean) {
        val architecture = outputs?.let {
            ""","architecture":{"output_modalities":[${it.split(' ').joinToString { m -> "\"$m\"" }}]}"""
        }.orEmpty()

        val listed = listedModels("""{"data":[{"id":"$id"$architecture}]}""")

        listed.isNotEmpty() shouldBe kept
    }

    @Test
    fun `models are listed newest first by their date in either shape, then undated by id, under their own names`() {
        val body = """{"data":[
            {"id":"models/gemini-pro-latest","display_name":"Gemini Pro Latest"},
            {"id":"old","created":1700000000},
            {"id":"claude-sonnet-5-5","display_name":"Claude Sonnet 5.5","created_at":"2026-10-01T00:00:00Z"},
            {"id":"a-model"},
            {"id":"openai/gpt-5.4-mini","name":"OpenAI: GPT-5.4 Mini","created":1770000000}
        ]}"""

        listedModels(body) shouldBe listOf(
            ListedModel("claude-sonnet-5-5", "Claude Sonnet 5.5"),
            ListedModel("openai/gpt-5.4-mini", "OpenAI: GPT-5.4 Mini"),
            ListedModel("old"),
            ListedModel("a-model"),
            ListedModel("gemini-pro-latest", "Gemini Pro Latest"),
        )
    }
}
