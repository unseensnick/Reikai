@file:OptIn(EngineTransport::class)

package reikai.translate.engine

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

class SpendingTest {

    private class Keyed(
        override val name: String,
        override val cacheKey: String,
        key: String,
    ) : TranslationEngine {
        override val id = 4L
        override val requiresApiKey = true
        override val isOffline = false
        override val tags = TagHandling.NONE
        override val credentials = Credentials(key = key)
        override suspend fun translate(request: TranslationRequest) = error("never asked")
    }

    private class Engine(
        override val isOffline: Boolean,
        override val requiresApiKey: Boolean,
        override val credentials: Credentials,
    ) : TranslationEngine {
        override val id = 0L
        override val name = "Engine"
        override val tags = TagHandling.NONE
        override suspend fun translate(request: TranslationRequest) = error("never asked")
    }

    @ParameterizedTest(name = "device {0}, needs key {1}, key {2}, header {3}, address {4}, body {5}: charges {6}")
    @CsvSource(
        "false, false, '', '', '', '', false",
        "false, true, '', '', '', '', true",
        "true, true, '', '', '', '', false",
        "true, false, abc, '', '', '', false",
        "false, false, abc, '', '', '', true",
        "false, false, ' ', '', '', '', false",
        "false, false, '', Content-Type, '', '', false",
        "false, false, '', X-Auth-Token, '', '', true",
        "false, false, '', x-api-key, '', '', true",
        "false, false, '', Authorization, '', '', true",
        "false, false, '', X-Access-Token, '', '', true",
        "false, false, '', Ocp-Apim-Subscription-Key, '', '', true",
        "false, false, '', Cookie, '', '', true",
        "false, false, '', Keep-Alive, '', '', false",
        "false, false, '', '', https://mt.example/t?q={text}, '', false",
        "false, false, '', '', https://mt.example/t?api_key=abc&q={text}, '', true",
        "false, false, '', '', https://mt.example/t?access_token=abc, '', true",
        "false, false, '', '', https://mt.example/t?keywords=a, '', false",
        "false, false, '', '', '', '{\"q\": {texts}}', false",
        "false, false, '', '', '', '{\"q\": {texts}, \"auth_key\": \"abc\"}', true",
        "false, false, '', '', '', '{\"q\": {texts}, \"accessToken\" : \"abc\"}', true",
        "false, false, '', '', '', '{\"q\": {texts}, \"max_tokens\": 400}', false",
    )
    fun `an engine charges when it needs a key or sends a credential anywhere one can sit, and never on the device`(
        offline: Boolean,
        needsKey: Boolean,
        key: String,
        header: String,
        address: String,
        body: String,
        charges: Boolean,
    ) {
        val credentials = Credentials(key, listOf(header).filter { it.isNotEmpty() }, address, body)

        Spending.charges(Engine(offline, needsKey, credentials)) shouldBe charges
    }

    // An OpenAI preset on gpt-5.4-mini with key sk-a agreed to; one thing changes at a time
    @ParameterizedTest(name = "{0}: the same payee {4}")
    @CsvSource(
        "nothing, OpenAI, 3:https://api.example/v1:gpt-5.4-mini, sk-a, true",
        "the name shown, ChatGPT, 3:https://api.example/v1:gpt-5.4-mini, sk-a, true",
        "the model, OpenAI, 3:https://api.example/v1:gpt-5.4, sk-a, false",
        "the address, OpenAI, 3:https://other.example/v1:gpt-5.4-mini, sk-a, false",
        "the key, OpenAI, 3:https://api.example/v1:gpt-5.4-mini, sk-b, false",
    )
    fun `consent is bound to the engine, its account and its model, never the name it shows`(
        changed: String,
        name: String,
        cacheKey: String,
        key: String,
        same: Boolean,
    ) {
        val agreed = Spending.payee(Keyed("OpenAI", "3:https://api.example/v1:gpt-5.4-mini", "sk-a"))

        (Spending.payee(Keyed(name, cacheKey, key)) == agreed) shouldBe same
    }
}
