package eu.kanade.tachiyomi.data.track.kavita

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import mihon.app.di.AppBindings
import okhttp3.Interceptor
import okhttp3.Request
import org.junit.jupiter.api.Test
import reikai.data.track.trackerTestDependencies
import tachiyomi.domain.source.service.SourceManager
import java.io.IOException

/** Kavita reads its server logins from the Kavita extension's own settings, one slot per source. */
class KavitaLoadOAuthTest {

    @Test
    fun `an uninstalled Kavita extension leaves every slot signed out`() {
        val sourceManager = mockk<SourceManager>()
        coEvery { sourceManager.get(any()) } returns null
        val kavita = Kavita(trackerTestDependencies(), AppBindings.providesJson(), lazyOf(sourceManager))

        kavita.loadOAuth("https://kavita.example/api")

        kavita.authentications!!.authentications.map { it.jwtToken } shouldBe listOf("", "", "")
    }

    /** It used to send "Bearer null", and then never tried to log in again until the app restarted. */
    @Test
    fun `a request with no login fails without reaching the server, and the next one tries again`() {
        val sourceManager = mockk<SourceManager>()
        coEvery { sourceManager.get(any()) } returns null
        val kavita = Kavita(trackerTestDependencies(), AppBindings.providesJson(), lazyOf(sourceManager))
        val chain = mockk<Interceptor.Chain> {
            every { request() } returns Request.Builder().url("https://kavita.example/api/Series/1").build()
        }

        repeat(2) { shouldThrow<IOException> { KavitaInterceptor(kavita).intercept(chain) } }

        verify(exactly = 0) { chain.proceed(any()) }
        coVerify(exactly = 6) { sourceManager.get(any()) }
    }
}
