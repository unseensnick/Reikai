package reikai.presentation.chapter

import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.text.style.ImageSpan
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import eu.kanade.presentation.components.AppBar
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.core.archive.ArchiveReader
import okio.Buffer
import okio.source
import reikai.data.chapter.ChapterFiles
import reikai.domain.chapter.OfflineRelease
import reikai.domain.library.StoredType
import reikai.domain.reader.ChapterProgress
import reikai.presentation.components.readProgressLabel
import reikai.presentation.reader.text.chapterSpanned
import reikai.util.runCatchingCancellable
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.FastScrollLazyColumn
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.components.material.padding
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.screens.EmptyScreen
import tachiyomi.presentation.core.screens.LoadingScreen
import java.io.File

/** The ordinary readers can request a missing page. This view only accepts verified local bytes. */
@Composable
internal fun OfflineChapter(view: OfflineRelease, onDismiss: () -> Unit) {
    val context = LocalContext.current
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            topBar = {
                AppBar(title = view.name, navigateUp = onDismiss, scrollBehavior = it)
            },
        ) { padding ->
            Column(Modifier.fillMaxSize().padding(padding)) {
                val saved = when (view.type) {
                    StoredType.MANGA -> ChapterProgress.Pages(view.progress.toInt(), 0)
                    StoredType.NOVELS -> ChapterProgress.Percent.clamped(view.progress)
                }
                Text(
                    listOfNotNull(stringResource(MR.strings.recovery_read_only), readProgressLabel(saved))
                        .joinToString(" • "),
                    modifier = Modifier.padding(MaterialTheme.padding.small),
                    style = MaterialTheme.typography.labelLarge,
                )
                key(view) {
                    val body by produceState<Result<OfflineBody>?>(null) {
                        val archive = LocalArchive()
                        try {
                            value = runCatchingCancellable {
                                withContext(Dispatchers.IO) {
                                    val file = view.files.open(view.path, view.proof)
                                    when (view.type) {
                                        StoredType.MANGA -> archive.pages(file, context.cacheDir)
                                        StoredType.NOVELS -> {
                                            val html = file.read(limit = MAX_HTML).decodeToString()
                                            OfflineBody.Novel(offlineNovelBlocks(html))
                                        }
                                    }
                                }
                            }
                            awaitCancellation()
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) { archive.close() }
                        }
                    }
                    when (val data = body?.getOrNull()) {
                        null -> if (body == null) LoadingScreen() else EmptyScreen(MR.strings.recovery_unverified)
                        is OfflineBody.Pages -> OfflinePages(data, view.progress)
                        is OfflineBody.Novel -> OfflineNovel(data.blocks)
                    }
                }
            }
        }
    }
}

private sealed interface OfflineBody {
    class Pages(val names: List<String>, val read: suspend (String) -> Buffer) : OfflineBody
    class Novel(val blocks: List<OfflineBlock>) : OfflineBody
}

// A novel's download holds its pictures, each up to 5 MB before encoding
private const val MAX_HTML = 64L * 1024 * 1024
private const val MAX_PAGE = 32L * 1024 * 1024
private const val MAX_ENTRIES = 10_000

internal fun offlinePageNames(names: List<String>): List<String> {
    val pages = names.filter { ImageUtil.isImage(it) }
    check(pages.isNotEmpty() && pages.size <= MAX_ENTRIES && pages.distinct().size == pages.size)
    return pages.sortedWith { a, b -> a.compareToCaseInsensitiveNaturalOrder(b) }
}

private class LocalArchive {
    private val lock = Mutex()
    private var reader: ArchiveReader? = null

    suspend fun pages(file: ChapterFiles.ChapterRead, cache: File): OfflineBody.Pages {
        file.names?.let { names ->
            return OfflineBody.Pages(offlinePageNames(names)) { Buffer().write(file.read(it, MAX_PAGE)) }
        }
        // A provider can swap a document after verification. Map an unlinked, private copy instead.
        val temp = File.createTempFile("chapter", ".cbz", cache)
        val archive = try {
            ParcelFileDescriptor.open(temp, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                temp.outputStream().use {
                    check(temp.delete())
                    file.writeTo(it)
                }
                ArchiveReader(descriptor).also { reader = it }
            }
        } finally {
            val _ = temp.delete()
        }
        val names = archive.useEntries { entries ->
            entries.take(MAX_ENTRIES + 1).toList().also { check(it.size <= MAX_ENTRIES) }
                .filter { it.isFile }.map { it.name }
        }
        return OfflineBody.Pages(offlinePageNames(names)) { name ->
            withContext(Dispatchers.IO) {
                lock.withLock {
                    checkNotNull(reader?.getInputStream(name)).source().use { input ->
                        val buffer = Buffer()
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (input.read(buffer, DEFAULT_BUFFER_SIZE.toLong()) < 0) break
                            check(buffer.size <= MAX_PAGE)
                        }
                        buffer
                    }
                }
            }
        }
    }

    // The memory mapping must outlive an IO read cancelled by closing the dialog.
    suspend fun close() = lock.withLock {
        reader?.close()
        reader = null
    }
}

@Composable
private fun OfflinePages(body: OfflineBody.Pages, progress: Long) {
    val last = body.names.lastIndex
    var index by rememberSaveable { mutableIntStateOf(progress.coerceIn(0, last.toLong()).toInt()) }
    Column {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            key(index) {
                val selected = body.names[index]
                var failed by remember { mutableStateOf(false) }
                val page by produceState<Result<Buffer>?>(null) {
                    value = runCatchingCancellable { body.read(selected) }
                }
                val data = page?.getOrNull()
                when {
                    page == null -> LoadingScreen()
                    failed || data == null -> EmptyScreen(MR.strings.recovery_unverified)
                    else -> AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { context ->
                            ReaderPageImageView(context).apply {
                                onImageLoadError = { failed = true }
                                setImage(
                                    data,
                                    isAnimated = false,
                                    config = ReaderPageImageView.Config(zoomDuration = 250),
                                )
                            }
                        },
                        onRelease = { it.recycle() },
                    )
                }
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = {
                index--
            }, enabled = index > 0) { Text(stringResource(MR.strings.spen_previous_page)) }
            Text(stringResource(MR.strings.novel_chapter_list_page_of, index + 1, last + 1))
            TextButton(onClick = {
                index++
            }, enabled = index < last) { Text(stringResource(MR.strings.spen_next_page)) }
        }
    }
}

internal sealed interface OfflineBlock {
    class Paragraph(val text: String) : OfflineBlock
    class Picture(val data: String?) : OfflineBlock
}

/** Flatten spans to inert text. Even a broken inline picture must never resolve its original URL. */
internal fun offlineNovelBlocks(html: String): List<OfflineBlock> = buildList {
    val parsed = chapterSpanned(html, baseUrl = null, displayWidth = 0, imageGetter = null)
    val plain = parsed.toString()
    var start = 0
    fun textUntil(end: Int) {
        plain.substring(start, end).lineSequence().filter { it.isNotBlank() }.forEach {
            add(OfflineBlock.Paragraph(it))
        }
    }
    for (image in parsed.getSpans(0, parsed.length, ImageSpan::class.java).sortedBy { parsed.getSpanStart(it) }) {
        textUntil(parsed.getSpanStart(image))
        val source = image.source.orEmpty()
        val header = source.substringBefore(',').lowercase()
        val inline = header.startsWith("data:image/") && header.endsWith(";base64")
        add(OfflineBlock.Picture(if (inline) source.substringAfter(',', "") else null))
        start = parsed.getSpanEnd(image)
    }
    textUntil(plain.length)
    check(isNotEmpty())
}

@Composable
private fun OfflineNovel(blocks: List<OfflineBlock>) {
    FastScrollLazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = MaterialTheme.padding.medium),
        verticalArrangement = Arrangement.spacedBy(MaterialTheme.padding.small),
    ) {
        items(blocks) { block ->
            when (block) {
                is OfflineBlock.Paragraph -> Text(block.text, style = MaterialTheme.typography.bodyLarge)
                is OfflineBlock.Picture -> {
                    val picture by produceState<Result<android.graphics.Bitmap>?>(null, block) {
                        value = runCatchingCancellable {
                            withContext(Dispatchers.Default) {
                                val bytes = Base64.decode(checkNotNull(block.data), Base64.DEFAULT)
                                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                val _ = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                                check(bounds.outWidth > 0 && bounds.outHeight > 0)
                                bounds.inJustDecodeBounds = false
                                bounds.inSampleSize = 1
                                while (maxOf(bounds.outWidth, bounds.outHeight) / bounds.inSampleSize > 1536) {
                                    bounds.inSampleSize *= 2
                                }
                                checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds))
                            }
                        }
                    }
                    val bitmap = picture?.getOrNull()
                    when {
                        picture == null -> Text(stringResource(MR.strings.loading))
                        bitmap == null -> Text(stringResource(MR.strings.recovery_unverified))
                        else -> Image(
                            bitmap.asImageBitmap(),
                            null,
                            Modifier.fillMaxWidth(),
                            contentScale = ContentScale.FillWidth,
                        )
                    }
                }
            }
        }
    }
}
