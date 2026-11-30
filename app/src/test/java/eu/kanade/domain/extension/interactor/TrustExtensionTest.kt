package eu.kanade.domain.extension.interactor

import android.content.pm.PackageInfo
import eu.kanade.domain.source.service.SourcePreferences
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import tachiyomi.core.common.preference.InMemoryPreferenceStore

/** Trusting an extension by hand holds for its later versions while the same key signs them. */
class TrustExtensionTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `a trusted extension stays trusted only for its own package and signing key`(
        case: String,
        stored: String?,
        pkgName: String,
        hash: String,
        trusted: Boolean,
    ) {
        val preferences = SourcePreferences(InMemoryPreferenceStore())
        val trust = TrustExtension(preferences)
        if (stored == null) trust.trust(PKG, KEY) else preferences.trustedExtensions.set(setOf(stored))
        val installed = mockk<PackageInfo>().apply { packageName = pkgName }

        trust.isTrusted(installed, listOf(hash), stores = emptyList()) shouldBe trusted
    }

    private companion object {
        const val PKG = "eu.kanade.tachiyomi.extension.en.example"
        const val KEY = "9add655a78e96c4ec7a53ef89dccb557cb5d767489fac5e785d671a5a75d4da"

        @JvmStatic
        fun cases() = listOf(
            Arguments.of("a later version signed by the same key", null, PKG, KEY, true),
            Arguments.of("the same package signed by another key", null, PKG, "other", false),
            Arguments.of("another package signed by the same key", null, "$PKG.other", KEY, false),
            Arguments.of("a version trusted before trust was per key", "$PKG:5:$KEY", PKG, KEY, true),
            Arguments.of("a per-version entry under another key", "$PKG:5:other", PKG, KEY, false),
        )
    }
}
