package reikai.translate.page.free

import io.kotest.assertions.throwables.shouldThrow
import org.junit.jupiter.api.Test

class OpenSessionsTest {

    @Test
    fun `work after the sessions close fails rather than run on freed memory`() {
        val sessions = OpenSessions(listOf(AutoCloseable {}))
        sessions.close()

        shouldThrow<IllegalStateException> { sessions.inside { "read" } }
    }
}
