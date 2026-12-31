package eu.kanade.tachiyomi.data.track.shikimori

import eu.kanade.tachiyomi.data.track.shikimori.dto.SMOAuth
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test

/** Shikimori stopped sending when a token was made, so the app dates it and has to store that date. */
class ShikimoriTokenTest {

    @Test
    fun `a token sent without its creation time is dated now, and keeps that date when stored`() {
        val token = Json.decodeFromString<SMOAuth>("""{"access_token":"a","expires_in":86400,"refresh_token":"r"}""")

        token.isExpired() shouldBe false
        val dated = token.copy(createdAt = token.createdAt - 100_000)
        Json.decodeFromString<SMOAuth>(Json.encodeToString(dated)).isExpired() shouldBe true
        Json.encodeToString(token).contains("created_at") shouldBe true
    }
}
