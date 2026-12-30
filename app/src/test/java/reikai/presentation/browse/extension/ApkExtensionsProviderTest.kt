package reikai.presentation.browse.extension

import eu.kanade.domain.extension.model.Extensions
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionUiModel
import eu.kanade.tachiyomi.ui.browse.extension.ExtensionsViewModel
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import reikai.domain.library.ContentType

/** An extension store counts as a novel repo only once it lists a novel apk. */
class ApkExtensionsProviderTest {

    @Test
    fun `a store listing no novel apk is a repo for manga only`() = runTest {
        val model = mockk<ExtensionsViewModel>(relaxed = true) {
            every { hasRepos } returns MutableStateFlow(true)
            every { novelExtensions } returns
                MutableStateFlow(Extensions(emptyList(), emptyList(), emptyList(), emptyList()))
        }

        ApkExtensionsProvider(model).reposFor.first() shouldBe setOf(ContentType.MANGA)
    }

    @Test
    fun `a store listing a novel apk is a repo for novels too`() = runTest {
        val model = mockk<ExtensionsViewModel>(relaxed = true) {
            every { hasRepos } returns MutableStateFlow(true)
            every { novelExtensions } returns
                MutableStateFlow(Extensions(emptyList(), emptyList(), listOf(mockk()), emptyList()))
        }

        ApkExtensionsProvider(model).reposFor.first() shouldBe setOf(ContentType.MANGA, ContentType.NOVELS)
    }

    @Test
    fun `an apk with an update pending names the version it brings`() {
        val pending = mockk<Extension.Loaded>(relaxed = true) { every { pkgName } returns "pkg" }
        val extensions = Extensions(listOf(pending), emptyList(), emptyList(), emptyList(), mapOf("pkg" to "1.6.8"))

        apkExtensionRows(extensions, emptyMap()) { ExtensionKey.Manga(it.pkgName) }!!.single().updateVersion shouldBe
            "1.6.8"
    }

    @Test
    fun `a completed installation clears an old error without hiding a failed update`() {
        val pending = mockk<Extension.Loaded>(relaxed = true) { every { pkgName } returns "pending" }
        val loaded = mockk<Extension.Loaded>(relaxed = true) { every { pkgName } returns "loaded" }
        val extensions = Extensions(listOf(pending), listOf(loaded), emptyList(), emptyList())
        val failure = InstallStep.Error("Interrupted")
        val downloads = mapOf("pending" to failure, "loaded" to failure)

        val rows = apkExtensionRows(extensions, downloads) { ExtensionKey.Manga(it.pkgName) }!!

        (rows.single { it.section == ExtensionSection.Installed }.payload as ExtensionUiModel.Item)
            .installStep shouldBe InstallStep.Idle
        (rows.single { it.section == ExtensionSection.Updates }.payload as ExtensionUiModel.Item)
            .installStep shouldBe failure
    }

    @Test
    fun `two same-language sources from one apk have distinct rows and share install progress`() {
        fun listing(id: Long) = mockk<Extension.Available>(relaxed = true) {
            every { pkgName } returns "test.extension"
            every { lang } returns "en"
            every { sources } returns
                listOf(Extension.Available.Source(id = id, lang = "en", name = "Demo", baseUrl = ""))
            every { store } returns mockk(relaxed = true) { every { indexUrl } returns "repo" }
        }
        val extensions = Extensions(emptyList(), emptyList(), listOf(listing(1), listing(2)), emptyList())
        val downloads = mapOf("test.extension" to InstallStep.Downloading)
        val rows = apkExtensionRows(extensions, downloads) { ExtensionKey.Manga(it.pkgName) }!!

        sectionExtensions(rows).map { it.listKey }.toSet().size shouldBe 3
        rows.map { (it.payload as ExtensionUiModel.Item).installStep } shouldBe List(2) { InstallStep.Downloading }
    }

    @Test
    fun `one package two stores list draws as two rows the list can key apart`() {
        fun listing(store: String) = mockk<Extension.Available>(relaxed = true) {
            every { pkgName } returns "pkg-1"
            every { lang } returns "en"
            every { this@mockk.store } returns mockk(relaxed = true) { every { indexUrl } returns store }
        }
        val extensions = Extensions(emptyList(), emptyList(), listOf(listing("a"), listing("b")), emptyList())

        val rows = apkExtensionRows(extensions, emptyMap()) { ExtensionKey.Manga(it.pkgName) }!!

        sectionExtensions(rows).map { it.listKey }.toSet().size shouldBe 3
    }
}
