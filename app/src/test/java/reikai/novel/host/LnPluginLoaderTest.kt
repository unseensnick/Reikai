package reikai.novel.host

import android.content.Context
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import reikai.novel.install.LnPluginScriptMissingException
import reikai.util.failureDetails
import java.io.File

/**
 * The storage tests never touch the network here: their NetworkHelper is a strict mock, so a download would
 * throw rather than quietly hand back the repo's latest script.
 */
class LnPluginLoaderTest {

    @TempDir
    lateinit var appFiles: File

    @TempDir
    lateinit var appCache: File

    private val url = "https://repo.test/plugins/novelbin.js"
    private val script = "exports.default = plugin; // v1"

    private val loader by lazy {
        val context = mockk<Context> {
            every { filesDir } returns appFiles
            every { cacheDir } returns appCache
        }
        LnPluginLoader(context, mockk())
    }

    @Test
    fun `a script download keeps the typed status through installation failure`() = runTest {
        val testClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("")
                .body("private-body".toResponseBody()).build()
        }.build()
        val download = LnPluginLoader(mockk(), mockk<NetworkHelper> { every { client } returns testClient })
        val error = shouldThrow<LnPluginException> { download.download(url) }
        val details = LnPluginScriptMissingException(url, error).failureDetails()
        details shouldContain "HTTP 403"
        details shouldNotContain "repo.test"
        details shouldNotContain "private-body"
    }

    @Test
    fun `an installed plugin loads the script stored for it`() = runTest {
        loader.store(url, script)

        loader.installed(url) shouldBe script
    }

    /** The name is derived from the URL, so changing the rule would strand every installed plugin. */
    @Test
    fun `a plugin is stored under the first half of its url's sha-256`() = runTest {
        loader.store(url, script)

        appFiles.resolve("lnplugins").listFiles()!!.single().name shouldBe "ae884cb00c1ba49571e958e3de009fad.js"
    }

    @Test
    fun `an uninstalled plugin has no script left to load`() = runTest {
        loader.store(url, script)

        val _ = loader.delete(url)

        loader.installed(url) shouldBe null
    }

    @Test
    fun `a plugin with no stored script has nothing to load`() = runTest {
        loader.installed(url) shouldBe null
    }

    /** Only an install or update stores a script, and it replaces the one that was running. */
    @Test
    fun `storing a script replaces the installed one`() = runTest {
        loader.store(url, script)

        loader.store(url, "exports.default = plugin; // v2")

        loader.installed(url) shouldBe "exports.default = plugin; // v2"
    }

    /** Scripts used to be kept in the cache folder; an upgrade keeps the version the user had. */
    @Test
    fun `a script left in the cache folder is loaded rather than lost`() = runTest {
        loader.store(url, script)
        val stored = appFiles.resolve("lnplugins").listFiles()!!.single()
        stored.renameTo(appCache.resolve("lnplugins").apply { mkdirs() }.resolve(stored.name))

        loader.installed(url) shouldBe script
    }

    /** A partial download left in the cache folder would fail to load, so it counts as missing. */
    @Test
    fun `a truncated script left in the cache folder has nothing to load`() = runTest {
        loader.store(url, "var plugin = { name: ")
        val stored = appFiles.resolve("lnplugins").listFiles()!!.single()
        stored.renameTo(appCache.resolve("lnplugins").apply { mkdirs() }.resolve(stored.name))

        loader.installed(url) shouldBe null
    }

    @Test
    fun `a stored stylesheet is loaded with its plugin`() = runTest {
        loader.storeStylesheet(url, ".box { color: red; }")

        loader.installedStylesheet(url) shouldBe ".box { color: red; }"
    }

    /** An update whose registry names no stylesheet drops the one the old version shipped, as LNReader does. */
    @Test
    fun `storing no stylesheet removes the stored one`() = runTest {
        loader.storeStylesheet(url, ".box { color: red; }")

        loader.storeStylesheet(url, null)

        loader.installedStylesheet(url) shouldBe null
    }

    @Test
    fun `deleting a plugin deletes its stylesheet`() = runTest {
        loader.store(url, script)
        loader.storeStylesheet(url, ".box { color: red; }")

        val _ = loader.delete(url)

        loader.installedStylesheet(url) shouldBe null
    }
}
