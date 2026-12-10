package reikai.util

import io.mockk.clearAllMocks
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.extension.AfterAllCallback
import org.junit.jupiter.api.extension.ExtensionContext

/**
 * Clears every mock's recorded calls and answers when a top-level test class ends. MockK keeps a mock's handler in a
 * map with a weak key and a strong value, and each call the handler records holds the mock, so no mock is ever
 * collected, nor anything its answers capture (whole test fixtures). Left alone, a test JVM's heap only grows.
 * Registered through autodetection beside [AppScopeSettler]; a Robolectric class runs on its own copy of MockK, which
 * [MockReleasingApplication] clears.
 */
class MockReleaser : AfterAllCallback {
    override fun afterAll(context: ExtensionContext) {
        // A nested class's end is not its outer class's, whose own cases may still use the mocks.
        if (!context.requiredTestClass.isAnnotationPresent(Nested::class.java)) clearAllMocks()
    }
}
