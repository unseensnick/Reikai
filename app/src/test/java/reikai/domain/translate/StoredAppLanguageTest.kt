package reikai.domain.translate

import android.app.Application
import android.app.LocaleManager
import android.os.Build
import android.os.LocaleList
import androidx.core.app.AppLocalesStorageHelper
import androidx.test.core.app.ApplicationProvider
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import mihon.core.migration.MigrationContext
import mihon.core.migration.migrations.LearnedNameLanguageMigration
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.util.ReflectionHelpers
import reikai.domain.library.StoredType
import reikai.presentation.recents.EmittingPreferenceStore
import java.util.Locale

/** The language translated into on a phone in French, in a process no screen was opened in. */
@RunWith(RobolectricTestRunner::class)
class StoredAppLanguageTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val preferences = TranslationPreferences(EmittingPreferenceStore(), StoredAppLanguage(context))
    private val phone = Locale.getDefault()
    private val sdk = Build.VERSION.SDK_INT

    @Before
    fun setUp() = Locale.setDefault(Locale.FRANCE)

    @After
    fun tearDown() {
        runOn(sdk)
        store("")
        Locale.setDefault(phone)
    }

    private fun runOn(sdk: Int) = ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)

    // What AppCompat keeps below Android 13 as the app's language is picked, which outlives the process
    private fun store(language: String) = AppLocalesStorageHelper.persistLocales(context, language)

    @Test
    fun `below Android 13 it is the app's language, as it is now, and the phone's once the app has none`() {
        runOn(Build.VERSION_CODES.S_V2)

        val read = listOf("en-GB", "es", "").map {
            store(it)
            preferences.targetOrDevice()
        }

        read shouldBe listOf("en", "es", "fr")
    }

    @Test
    fun `from Android 13 it is the language the system holds for the app, and the phone's where it holds none`() {
        val locales = context.getSystemService(LocaleManager::class.java)

        val read = listOf("en-GB", "").map {
            locales.applicationLocales = LocaleList.forLanguageTags(it)
            preferences.targetOrDevice()
        }

        read shouldBe listOf("en", "fr")
    }

    @Test
    fun `a language set to translate into stands over the app's`() {
        runOn(Build.VERSION_CODES.S_V2)
        store("en")
        preferences.targetLanguage().set("es")

        preferences.targetOrDevice() shouldBe "es"
    }

    @Test
    fun `an upgrade run in the background gives learned names the app's language, never the phone's`() = runTest {
        runOn(Build.VERSION_CODES.S_V2)
        store("en")
        val glossary = FakeGlossaryRepository().apply {
            stored[StoredType.NOVELS to 1L] = listOf(GlossaryTerm("레온", "Leon", learned = true))
        }

        val _ = LearnedNameLanguageMigration(glossary, preferences)
            .invoke(MigrationContext(dryrun = false, previousVersion = 216))

        glossary.terms(StoredType.NOVELS, 1).single().language shouldBe "en"
    }
}
