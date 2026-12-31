package reikai.novel.source

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import mihon.core.common.cache.TtlDiskCache
import mihon.data.cache.ChapterCache
import reikai.util.testAppScope
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The real cache over a fresh directory of its own, so no test reads text another one fetched. */
fun testChapterTextCache(chapterCache: ChapterCache = testChapterCache()): NovelChapterTextCache =
    NovelChapterTextCache(chapterCache, Json)

fun testChapterCache(
    scope: CoroutineScope = testAppScope(),
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    saveDelay: Duration = 2.seconds,
    root: File = Files.createTempDirectory("chapter_cache").toFile().apply { deleteOnExit() },
): ChapterCache {
    val context = mockk<Context> {
        every { cacheDir } returns root
        every { noBackupFilesDir } returns root
    }
    return ChapterCache(context, Json, scope, dispatcher) { dir, index, ttl ->
        TtlDiskCache(dir, index, ttl, scope, saveDelay = saveDelay, dispatcher = dispatcher)
    }
}
