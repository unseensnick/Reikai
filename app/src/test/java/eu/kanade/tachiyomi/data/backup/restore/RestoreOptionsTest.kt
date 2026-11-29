package eu.kanade.tachiyomi.data.backup.restore

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** The options reach the restore worker as a positional array, so a queued restore must read them back. */
class RestoreOptionsTest {

    @Test
    fun `keeping library categories survives the trip to the worker`() {
        val options = RestoreOptions(keepLibraryCategories = true)

        RestoreOptions.fromBooleanArray(options.asBooleanArray()) shouldBe options
    }

    @Test
    fun `an array written before the keep choice reads it as off, as Mihon restores`() {
        val older = booleanArrayOf(true, true, true, true, true, true, true)

        RestoreOptions.fromBooleanArray(older).keepLibraryCategories shouldBe false
    }
}
