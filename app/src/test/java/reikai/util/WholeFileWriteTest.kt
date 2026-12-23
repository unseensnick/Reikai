package reikai.util

import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Path
import java.time.Duration

class WholeFileWriteTest {

    @TempDir
    lateinit var dir: File

    // A power cut cannot be staged here, so the JVM's own record of what was forced to disk stands for it
    @Test
    fun `the text is forced to disk`() {
        val file = File(dir, "queue.json").apply { writeText("old") }

        val forced = forcedToDisk { file.writeTextWhole("new") }

        forced.filter { it.startsWith(File(dir, "queue.json").path) }.shouldNotBeEmpty()
    }

    @Test
    fun `a write that fails keeps what was there and leaves nothing beside it`() {
        // A folder with something in it, which no file can be moved over
        val file = File(dir, "queue.json").apply { mkdirs() }
        File(file, "held").writeText("old")

        val failed = runCatching { file.writeTextWhole("new") }.exceptionOrNull()

        (failed is IOException) shouldBe true
        dir.walk().filter { it.isFile }.map { it.name }.toList() shouldBe listOf("held")
    }

    /** The files [write] forces, from the JVM's flight recorder, by name as Android's class path has none of it. */
    private fun forcedToDisk(write: () -> Unit): List<String> {
        val recorder = Class.forName("jdk.jfr.Recording")
        val recording = recorder.getConstructor().newInstance() as AutoCloseable
        return recording.use {
            val settings = recorder.getMethod("enable", String::class.java).invoke(it, "jdk.FileForce")
            Class.forName("jdk.jfr.EventSettings").getMethod("withThreshold", Duration::class.java)
                .invoke(settings, Duration.ZERO)
            recorder.getMethod("start").invoke(it)
            write()
            recorder.getMethod("stop").invoke(it)
            val dump = File(dir, "forced.jfr").toPath()
            recorder.getMethod("dump", Path::class.java).invoke(it, dump)
            val events = Class.forName("jdk.jfr.consumer.RecordingFile").getMethod("readAllEvents", Path::class.java)
                .invoke(null, dump) as List<*>
            val path = Class.forName("jdk.jfr.consumer.RecordedObject").getMethod("getString", String::class.java)
            events.map { event -> path.invoke(event, "path") as String }
        }
    }
}
