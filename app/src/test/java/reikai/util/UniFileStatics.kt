package reikai.util

import android.net.Uri
import android.provider.DocumentsContract
import android.text.TextUtils
import com.hippo.unifile.UniFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic

/**
 * What unifile's file-backed implementation and the storage gateway ask of android.jar's statics, which the JVM
 * test jar throws on: a plain-file test outside Robolectric stubs them around each test. A file-backed UniFile is
 * never a tree document, so its listing needs no count query.
 */
fun stubUniFileStatics() {
    mockkStatic(TextUtils::class, Uri::class, DocumentsContract::class)
    every { TextUtils.isEmpty(any()) } answers { firstArg<CharSequence?>().isNullOrEmpty() }
    // Each file's own address, as a real one is, so a cache keyed by it keeps two folders apart
    every { Uri.fromFile(any()) } answers {
        val path = firstArg<java.io.File>().path
        mockk(relaxed = true) { every { this@mockk.toString() } returns path }
    }
    every { DocumentsContract.isTreeUri(any()) } returns false
}

fun unstubUniFileStatics() = unmockkStatic(TextUtils::class, Uri::class, DocumentsContract::class)

/**
 * A downloads folder for an engine test that never reads back what it writes: it stays empty, and a folder made in
 * it is another such folder under the asked name, since findOrMakeFolder checks a made folder's name. Its listing
 * asks DocumentsContract, so the test also calls [stubUniFileStatics].
 */
fun emptyFolderFake(name: String = "downloads"): UniFile = mockk(relaxed = true) {
    every { this@mockk.name } returns name
    every { isFile } returns false
    every { findFile(any()) } returns null
    every { listFiles() } returns emptyArray()
    every { createDirectory(any()) } answers { emptyFolderFake(firstArg()) }
}
