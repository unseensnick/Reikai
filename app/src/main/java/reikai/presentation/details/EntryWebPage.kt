package reikai.presentation.details

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.net.toUri
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.domain.manga.model.toSManga
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.copyToClipboard
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import reikai.domain.entry.EntryId
import reikai.domain.source.SourceKey
import reikai.domain.source.mangaUrlOrNull
import reikai.novel.source.NovelSource
import reikai.presentation.webview.toWebViewScreen
import reikai.util.runCatchingCancellable
import tachiyomi.domain.manga.model.Manga
import java.util.concurrent.ConcurrentHashMap

/**
 * The web page of the member the details screen shows (the selected chip's, else the anchor's), which the
 * assistant link, WebView, Share and Copy link all open. Null hides those actions, so none is a tap that
 * does nothing.
 */
@Immutable
data class EntryWebPage(val url: String, val source: SourceKey, val viewed: EntryId) {
    companion object {
        fun of(url: String?, source: SourceKey, viewed: EntryId): EntryWebPage? =
            // Web addresses only: a source sets this, Share grants a read of a content one, WebView loads a file one.
            url?.takeIf { it.toHttpUrlOrNull() != null }?.let { EntryWebPage(it, source, viewed) }
    }
}

/** Upstream's rule: only an HTTP source has a page, and one whose address rule throws has none. */
fun Manga.webPageIn(source: Source): EntryWebPage? {
    val http = source as? HttpSource ?: return null
    return EntryWebPage.of(http.mangaUrlOrNull(toSManga()), SourceKey.Manga(source.id), EntryId.Manga(id))
}

suspend fun NovelSource.webPageOf(novelId: Long, url: String): EntryWebPage? =
    EntryWebPage.of(webUrl(url, isNovel = true), SourceKey.Novel(id), EntryId.Novel(novelId))

/**
 * The shown member's page per [K], asked of its source once per key and never on the render path: [of]
 * answers from [pages], starting the ask on a key's first sight. An ask that suspends (an LN plugin
 * queues every call behind one lock) answers null until it lands, so a derivation reading [of] takes
 * [pages] as an input. One that never suspends lands before [of] returns.
 */
internal class ShownWebPage<K : Any>(
    private val scope: CoroutineScope,
    private val resolve: suspend (K) -> EntryWebPage?,
) {
    private val asked = ConcurrentHashMap.newKeySet<K>()

    val pages: StateFlow<Map<K, EntryWebPage?>>
        field = MutableStateFlow(emptyMap())

    fun of(key: K): EntryWebPage? {
        if (asked.add(key)) {
            scope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
                // A source that cannot address the member has no page, as one with no address rule.
                val page = runCatchingCancellable { resolve(key) }.getOrNull()
                pages.update { it + (key to page) }
            }
        }
        return pages.value[key]
    }
}

/** The details body's actions on [EntryWebPage], plus the tag copy, its other clipboard write. */
internal class EntryWebActions(
    val openWebView: (() -> Unit)?,
    val share: (() -> Unit)?,
    val copyUrl: (() -> Unit)?,
    val copyTag: (String) -> Unit,
)

@Composable
internal fun rememberEntryWebActions(page: EntryWebPage?, title: String): EntryWebActions {
    val context = LocalContext.current
    val navigator = LocalNavigator.currentOrThrow
    return remember(page, title, context, navigator) {
        EntryWebActions(
            openWebView = page?.let {
                { navigator.push(it.source.toWebViewScreen(it.url, title, (it.viewed as? EntryId.Novel)?.rawId)) }
            },
            share = page?.let {
                {
                    try {
                        context.startActivity(it.url.toUri().toShareIntent(context, type = "text/plain"))
                    } catch (e: Exception) {
                        context.toast(e.message)
                    }
                }
            },
            copyUrl = page?.let { { context.copyToClipboard(it.url, it.url) } },
            copyTag = { if (it.isNotEmpty()) context.copyToClipboard(it, it) },
        )
    }
}
