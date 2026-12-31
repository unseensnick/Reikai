package eu.kanade.presentation.more.settings.screen.data

import androidx.lifecycle.SavedStateHandle
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CreateBackupViewModelTest {

    /** The backup was made with the default options, whatever had been ticked. */
    @Test
    fun `the options outlive Android closing the app behind the file picker`() {
        val saved = SavedStateHandle()
        CreateBackupViewModel(saved).toggle({ options, enabled -> options.copy(history = enabled) }, false)

        CreateBackupViewModel(saved).state.value.options shouldBe BackupOptions(history = false)
    }
}
