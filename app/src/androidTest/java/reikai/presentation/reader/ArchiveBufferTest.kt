package reikai.presentation.reader

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import mihon.core.archive.ArchiveReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ArchiveBufferTest {

    @Test
    fun partialReadsLeaveTheRestOfTheBufferAlone() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val zip = File.createTempFile("offset", ".zip", cache)
        try {
            ZipOutputStream(zip.outputStream()).use {
                it.putNextEntry(ZipEntry("entry"))
                it.write(byteArrayOf(1, 2, 3))
            }
            ParcelFileDescriptor.open(zip, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                ArchiveReader(descriptor).use { reader ->
                    requireNotNull(reader.getInputStream("entry")).use { stream ->
                        val buffer = ByteArray(5) { 9 }
                        assertEquals(0, stream.read(buffer, 1, 0))
                        assertEquals(2, stream.read(buffer, 2, 2))
                        assertArrayEquals(byteArrayOf(9, 9, 1, 2, 9), buffer)
                        assertEquals(1, stream.read(buffer, 1, 3))
                        assertArrayEquals(byteArrayOf(9, 3, 1, 2, 9), buffer)
                        assertEquals(-1, stream.read(buffer, 2, 2))
                        assertEquals(0, stream.read(buffer, 2, 0))
                    }
                }
            }
        } finally {
            val _ = zip.delete()
        }
    }
}
