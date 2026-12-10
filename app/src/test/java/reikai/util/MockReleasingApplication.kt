package reikai.util

import android.app.Application
import io.mockk.clearAllMocks
import org.robolectric.TestLifecycleApplication
import java.lang.reflect.Method

/**
 * The application every Robolectric test runs on (`robolectric.properties`). Robolectric loads its own copy of MockK
 * in each sandbox, which [MockReleaser] cannot reach, so this clears that copy's mocks when a new test class starts
 * there: before its first test's instance exists, so none of that class's own mocks are touched.
 */
class MockReleasingApplication : Application(), TestLifecycleApplication {

    override fun beforeTest(method: Method) {
        // An inherited test reads as its base class, which costs only a clear between two tests
        if (lastClass != null && lastClass != method.declaringClass) clearAllMocks()
        lastClass = method.declaringClass
    }

    override fun prepareTest(test: Any) = Unit

    override fun afterTest(method: Method) = Unit

    private companion object {
        // One per sandbox, since each loads this class again; the application itself is new for every test
        var lastClass: Class<*>? = null
    }
}
