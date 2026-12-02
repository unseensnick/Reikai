package reikai.novel.download

import android.util.Base64
import eu.kanade.tachiyomi.network.await
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import reikai.novel.content.NovelChapterAddress
import reikai.novel.content.NovelImageSources
import reikai.novel.network.NovelImageClient
import reikai.util.runCatchingCancellable

private const val MAX_INLINE_BYTES = 5L * 1024 * 1024

/**
 * Inlines a downloaded chapter's images as `data:` URIs so the saved HTML is self-contained and reads
 * offline without file access. Base64 into the HTML rather than LNReader's separate files plus a
 * `file://` src: the reader loads chapter HTML through `loadDataWithBaseURL` with a remote or null
 * base, so `file://` images would be cross-origin-blocked unless the WebView enabled
 * `setAllowFileAccessFromFileURLs`, which the security rules forbid. Chapters are mostly text, so the
 * roughly 33% inflation is negligible; a per-image failure leaves the original `src`.
 */
suspend fun inlineChapterImages(html: String, baseSite: String, images: NovelImageClient): String {
    // As a fragment, as the reader parses a chapter: a whole-document parse moves a leading <style>, <script>
    // or <link> into a head this never writes out, so a chapter with a picture lost its styling.
    val document = Jsoup.parseBodyFragment(html)
    if (document.select("img, picture").isEmpty()) return html
    // Pretty-printing reflows the markup, which folds the line breaks inside a paragraph the source
    // styles as preformatted; only the image sources are meant to change here. Same trap as the
    // sanitiser's, in NovelHtmlUtils.
    document.outputSettings().prettyPrint(false)
    NovelImageSources.promoteLazySources(document.body())
    // Both readers prefer a srcset over src, so a stored image keeps one source: the one inlined.
    NovelImageSources.unwrapPictures(document)

    for (img in document.select("img")) {
        // The srcset wins over src, as in both readers, since a lazy loader leaves a placeholder in src. Widest
        // first, because a stored copy is read at whatever width the device has, then narrower when one is over the
        // cap or gone. Never src beside a srcset, which can be a spinner: a picture nothing stores stays remote.
        // A srcset of placeholders alone (a data: entry, an address no web request can reach) counts as none.
        val reachable = { address: String ->
            NovelChapterAddress.absolute(baseSite, address).takeIf(NovelChapterAddress::isWebAddress)
        }
        val _ = NovelImageSources.srcsetWidestFirst(img).mapNotNull(reachable)
            .ifEmpty { listOfNotNull(reachable(img.attr("src"))) }
            .distinct()
            .firstOrNull { inline(img, it, images) }
    }
    return document.body().html()
}

/** Stores the picture at [address] in [img] as a `data:` address; false, leaving [img] as it was, when it cannot. */
private suspend fun inline(img: Element, address: String, images: NovelImageClient): Boolean =
    // Suspending, so a pause cancels the fetch in flight and ends the loop, rather than fetching
    // every picture left for a result the cancelled drain throws away.
    runCatchingCancellable {
        images.newCall(address).await().use { response ->
            if (!response.isSuccessful) return@use false
            val body = response.body
            // Bound the read itself, not just the post-read size: a lying or unknown (-1)
            // content-length would otherwise let body.bytes() pull an arbitrarily large image
            // fully into memory before any size check could reject it.
            if (body.contentLength() > MAX_INLINE_BYTES) return@use false
            val source = body.source()
            source.request(MAX_INLINE_BYTES + 1)
            if (source.buffer.size > MAX_INLINE_BYTES) return@use false
            val mime = response.header("Content-Type")?.substringBefore(';')?.takeIf { it.startsWith("image/") }
            val inlined = inlinedImageAddress(source.readByteArray(), mime) ?: return@use false
            img.attr("src", inlined)
            dropCandidates(img)
            true
        }
    }.getOrDefault(false)

/**
 * A picture as a `data:` address a chapter carries in itself, or null when it is empty or over the cap a
 * stored chapter's pictures and a local chapter's stylesheet pictures are held to. [mime] defaults to
 * JPEG, which the decoders sniff past.
 */
fun inlinedImageAddress(bytes: ByteArray, mime: String?): String? {
    if (bytes.isEmpty() || bytes.size > MAX_INLINE_BYTES) return null
    return "data:${mime ?: "image/jpeg"};base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
}

private fun dropCandidates(img: Element) {
    img.removeAttr("srcset")
    img.removeAttr("sizes")
}
