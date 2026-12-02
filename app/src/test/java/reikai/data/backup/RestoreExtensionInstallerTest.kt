package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupExtension
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.extension.model.InstallStep
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import mihon.data.extension.service.ExtensionStoreService
import mihon.domain.extension.model.ContentWarning
import mihon.domain.extension.model.ExtensionStore
import mihon.domain.extension.repository.ExtensionStoreRepository
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import reikai.novel.install.LnPluginInstaller
import reikai.novel.registry.LnRegistryEntry
import reikai.novel.registry.LnRepoRegistries
import java.io.IOException

/** After a restore: the repos the user trusted, and the backup's apps that did not come back. */
class RestoreExtensionInstallerTest {

    private val stored = mutableListOf<ExtensionStore>()
    private val storeRepository = mockk<ExtensionStoreRepository> {
        coEvery { upsert(any()) } answers { stored += firstArg<ExtensionStore>() }
    }

    private val addedPluginRepos = mutableListOf<String>()

    private fun installer(
        liveKey: String?,
        sources: RestoreInstallSources = mockk(),
        pluginInstaller: LnPluginInstaller = mockk(),
        pluginRepoReachable: Boolean = true,
        extensionManager: ExtensionManager = mockk(),
    ) = RestoreExtensionInstaller(
        sources = sources,
        storeService = mockk<ExtensionStoreService> {
            coEvery { fetch(URL) } returns
                (liveKey?.let { Result.success(store(it)) } ?: Result.failure(IOException("unreachable")))
        },
        storeRepository = storeRepository,
        pluginRepos = mockk<LnRepoRegistries> {
            coEvery { add(any()) } answers {
                if (pluginRepoReachable) {
                    addedPluginRepos += firstArg<String>()
                    Result.success(Unit)
                } else {
                    Result.failure(IOException("unreachable"))
                }
            }
        },
        extensionManager = extensionManager,
        pluginInstaller = pluginInstaller,
    )

    @Test
    fun `a trusted repo still signing with the key the user saw is added`() = runTest {
        val _ = installer(liveKey = KEY).addTrusted(ApprovedRepos(apps = mapOf(URL to KEY)))

        stored.single().signingKey shouldBe KEY
    }

    // The Restore screen approves the key as the repo spelled it then, which can differ from its spelling now.
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a trusted repo can spell the same certificate fingerprint differently at restore time`(
        approvedFormatted: Boolean,
    ) =
        runTest {
            val digest = "ab".repeat(32)
            val formatted = digest.uppercase().chunked(2).joinToString(":")
            val (approved, live) = if (approvedFormatted) formatted to digest else digest to formatted

            val _ = installer(liveKey = live).addTrusted(ApprovedRepos(apps = mapOf(URL to approved)))

            stored.single().signingKey shouldBe live
        }

    @Test
    fun `a trusted repo that changed its key since the Restore screen is not added`() = runTest {
        val _ = installer(liveKey = "other").addTrusted(ApprovedRepos(apps = mapOf(URL to KEY)))

        stored.shouldBeEmpty()
    }

    @Test
    fun `a trusted repo whose key changed is reported`() = runTest {
        installer(liveKey = "other").addTrusted(ApprovedRepos(apps = mapOf(URL to KEY))) shouldBe
            listOf("Repo not added (signing key changed): $URL")
    }

    @Test
    fun `a trusted repo that cannot be reached is reported`() = runTest {
        installer(liveKey = null).addTrusted(ApprovedRepos(apps = mapOf(URL to KEY))) shouldBe
            listOf("Repo not added (unreachable): $URL")
    }

    @Test
    fun `a trusted plugin repo is added`() = runTest {
        val _ = installer(liveKey = KEY).addTrusted(ApprovedRepos(plugins = setOf(PLUGIN_REPO)))

        addedPluginRepos shouldBe listOf(PLUGIN_REPO)
    }

    @Test
    fun `a trusted plugin repo that cannot be reached is reported`() = runTest {
        installer(
            liveKey = KEY,
            pluginRepoReachable = false,
        ).addTrusted(ApprovedRepos(plugins = setOf(PLUGIN_REPO))) shouldBe
            listOf("Repo not added (unreachable): $PLUGIN_REPO")
    }

    // The restore log is shared in bug reports, and a private repo's query can carry a token.
    @Test
    fun `a reported repo is named without its query`() = runTest {
        installer(
            liveKey = KEY,
            pluginRepoReachable = false,
        ).addTrusted(ApprovedRepos(plugins = setOf("$PLUGIN_REPO?token=secret"))) shouldBe
            listOf("Repo not added (unreachable): $PLUGIN_REPO")
    }

    @Test
    fun `a missing app no repo lists is reported, not counted as installed`() = runTest {
        val app = RestoreItem.App("pkg.foo", "Foo")
        val sources = mockk<RestoreInstallSources> {
            coEvery { missing(any(), any()) } returns listOf(app)
            coEvery { device() } returns RepoListings()
        }

        installer(liveKey = KEY, sources).install(listOf(BackupExtension("pkg.foo", "Foo")), emptyMap()) shouldBe
            listOf(RestoreExtensionInstaller.NotInstalled("Foo", RestoreExtensionInstaller.Reason.NotListed))
    }

    // A dismissed prompt reports as Idle, not a failure to retry; one never answered must not hold up the rest.
    @ParameterizedTest
    @EnumSource(InstallEnd::class)
    fun `a missing app is reported by how its install ended`(end: InstallEnd) = runTest {
        installListed(end.steps()) shouldBe
            listOfNotNull(end.reason?.let { RestoreExtensionInstaller.NotInstalled("Foo", it) })
    }

    enum class InstallEnd(val steps: () -> Flow<InstallStep>, val reason: RestoreExtensionInstaller.Reason?) {
        INSTALLED({ flowOf(InstallStep.Pending, InstallStep.Installing, InstallStep.Installed) }, null),
        DISMISSED({ flowOf(InstallStep.Pending, InstallStep.Idle) }, RestoreExtensionInstaller.Reason.InstallCancelled),
        FAILED(
            { flowOf(InstallStep.Pending, InstallStep.Error("failed")) },
            RestoreExtensionInstaller.Reason.InstallFailed,
        ),
        NEVER_COMPLETES(
            {
                flow {
                    emit(InstallStep.Pending)
                    awaitCancellation()
                }
            },
            RestoreExtensionInstaller.Reason.TimedOut,
        ),
    }

    /** Restores the backup's one missing app, which a trusted repo lists, through an install that emits [steps]. */
    private suspend fun installListed(steps: Flow<InstallStep>): List<RestoreExtensionInstaller.NotInstalled> {
        val listing = Extension.Available(
            name = "Foo",
            pkgName = "pkg.foo",
            versionName = "1",
            versionCode = 1,
            libVersion = 1.6,
            lang = "en",
            contentWarning = ContentWarning.SAFE,
            kind = Extension.Kind.MANGA,
            sources = emptyList(),
            apkUrl = "a.apk",
            iconUrl = "a.png",
            store = store(KEY),
        )
        val sources = mockk<RestoreInstallSources> {
            coEvery { missing(any(), any()) } returns listOf(RestoreItem.App("pkg.foo", "Foo"))
            coEvery { device() } returns RepoListings(apps = listOf(listing))
        }
        return installer(
            liveKey = KEY,
            sources,
            extensionManager = mockk { every { installExtension(listing) } returns steps },
        ).install(listOf(BackupExtension("pkg.foo", "Foo")), emptyMap())
    }

    // A plugin the backup never loaded is named by its script's file; the Restore screen named it by its listing.
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a listed plugin is reported under its listing's name only when its install fails`(installs: Boolean) =
        runTest {
            val pluginInstaller = mockk<LnPluginInstaller> {
                if (installs) {
                    coEvery { installFromUrl(any(), any()) } returns mockk()
                } else {
                    coEvery { installFromUrl(any(), any()) } throws IllegalStateException()
                }
            }

            installer(liveKey = KEY, listedPlugin(), pluginInstaller).install(emptyList(), emptyMap()) shouldBe
                listOfNotNull(
                    RestoreExtensionInstaller.NotInstalled("Royal Road", RestoreExtensionInstaller.Reason.InstallFailed)
                        .takeUnless { installs },
                )
        }

    private fun listedPlugin(): RestoreInstallSources {
        val plugin = RestoreItem.Plugin(PLUGIN_URL, null, "plugin")
        return mockk<RestoreInstallSources> {
            coEvery { missing(any(), any()) } returns listOf(plugin)
            coEvery { device() } returns RepoListings(
                plugins = listOf(
                    LnRegistryEntry(
                        id = "p",
                        name = "Royal Road",
                        version = "1",
                        site = "s",
                        lang = "English",
                        url = PLUGIN_URL,
                    ),
                ),
            )
        }
    }

    private companion object {
        const val PLUGIN_URL = "https://plugins.example/plugin.js"
        const val PLUGIN_REPO = "https://plugins.example/plugins.min.json"
        const val URL = "https://repo.example/index.min.json"
        const val KEY = "key"

        fun store(key: String) = ExtensionStore(
            indexUrl = URL,
            name = "Repo",
            badgeLabel = "Repo",
            signingKey = key,
            contact = ExtensionStore.Contact(website = URL, discord = null),
            isLegacy = false,
            extensionListUrl = null,
            iconUrl = null,
        )
    }
}
