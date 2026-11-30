package reikai.network

import eu.kanade.tachiyomi.network.GET
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import java.io.IOException

/** Far above the largest public index, which is under 2 MB. */
const val MAX_REPOSITORY_INDEX_BYTES = 32L shl 20

// The solver wraps the body in JSON; its strings may need escaping before adding envelope fields.
private const val MAX_REPOSITORY_SOLVER_ENVELOPE_BYTES = 64L shl 20

private object RepositoryIndexRequest

/** Mark repository traffic so a bypass can enforce its limit before buffering a body. */
fun repositoryIndexRequest(url: String): Request =
    GET(url).newBuilder().tag(RepositoryIndexRequest::class.java, RepositoryIndexRequest).build()

internal val Request.isRepositoryIndex: Boolean
    get() = tag(RepositoryIndexRequest::class.java) != null

internal fun BufferedSource.capRepositorySolverEnvelope(): BufferedSource =
    capRepositoryBody(MAX_REPOSITORY_SOLVER_ENVELOPE_BYTES)

class RepositoryIndexTooLargeException : IOException("Repository index too large")

/** Bound the decoded body before a repository parser can buffer the whole index. */
fun BufferedSource.capRepositoryIndex(): BufferedSource = capRepositoryBody(MAX_REPOSITORY_INDEX_BYTES)

/**
 * Bounds a repository index's bytes on the wire too, which a network interceptor sees before OkHttp unzips
 * them: a gzip body of empty blocks decodes to nothing, so the decoded cap alone never stops its download.
 */
internal fun OkHttpClient.Builder.capRepositoryIndexDownloads(): OkHttpClient.Builder =
    addNetworkInterceptor(RepositoryIndexWireCap)

internal object RepositoryIndexWireCap : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        if (!chain.request().isRepositoryIndex) return response
        val body = response.body
        if (body.contentLength() > MAX_REPOSITORY_INDEX_BYTES) {
            response.close()
            throw RepositoryIndexTooLargeException()
        }
        val capped = body.source().capRepositoryIndex().asResponseBody(body.contentType(), body.contentLength())
        return response.newBuilder().body(capped).build()
    }
}

private fun BufferedSource.capRepositoryBody(maxBytes: Long): BufferedSource = object : ForwardingSource(this) {
    private var total = 0L

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (total > maxBytes) throw RepositoryIndexTooLargeException()
        val read = super.read(sink, minOf(byteCount, maxBytes - total + 1))
        if (read > 0) {
            total += read
            if (total > maxBytes) throw RepositoryIndexTooLargeException()
        }
        return read
    }
}.buffer()
