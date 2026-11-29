package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.create.BackupProtoWriter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.GZIPOutputStream

/**
 * A backup entry that does not decode reaches the Restore screen as the localized invalid-backup
 * message, as Mihon's whole-file decoder reported it, rather than the serializer's own text.
 */
class BackupProtoReaderTest {

    @BeforeEach
    fun setUp() {
        mockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
    }

    @AfterEach
    fun tearDown() {
        unmockkStatic("tachiyomi.core.common.i18n.LocalizeKt")
    }

    @Test
    fun `an entry that does not decode fails with the invalid backup message`() = runTest {
        // Field 1, the source id, is a number but arrives as a length-delimited string.
        val entry = byteArrayOf(0x0A, 0x01, 'a'.code.toByte())
        val file = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { BackupProtoWriter.writeField(it, 1, entry) }
        }
        val context = mockk<Context> {
            every { contentResolver.openInputStream(any()) } returns file.toByteArray().inputStream()
            every { stringResource(MR.strings.invalid_backup_file_unknown) } returns "Invalid backup"
        }

        val error = shouldThrow<IOException> {
            BackupProtoReader(context).read(mockk<Uri>()) { _, data ->
                ProtoBuf.decodeFromByteArray(BackupManga.serializer(), data)
            }
        }

        error.message shouldBe "Invalid backup"
    }

    // A JSON backup from another app is picked by mistake often enough to deserve its own message.
    @ParameterizedTest
    @ValueSource(strings = ["{}", "{\"version\":1}", "{\n  \"a\": 1}"])
    fun `a JSON file says it is JSON rather than an unknown file`(text: String) = runTest {
        val context = mockk<Context> {
            every { contentResolver.openInputStream(any()) } returns text.encodeToByteArray().inputStream()
            every { stringResource(MR.strings.invalid_backup_file_json) } returns "A JSON file"
        }

        val error = shouldThrow<IOException> { BackupProtoReader(context).read(mockk<Uri>()) { _, _ -> } }

        error.message shouldBe "A JSON file"
    }

    // A few-KB gzip file can declare and inflate one field far past the heap, and the out-of-memory
    // error buffering it raises is no Exception, so it would end the app rather than show the message.
    @Test
    fun `a field larger than any backup entry reads as invalid without being buffered`() = runTest {
        val length = BackupProtoReader.MAX_FIELD_BYTES + 1
        val file = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { gzip ->
                gzip.write(byteArrayOf(0x0A)) // field 1, length-delimited
                var left = length
                while (left >= 0x80) {
                    gzip.write(((left and 0x7F) or 0x80).toInt())
                    left = left ushr 7
                }
                gzip.write(left.toInt())
                val zeros = ByteArray(1 shl 16)
                var written = 0L
                while (written < length) {
                    val n = minOf(zeros.size.toLong(), length - written).toInt()
                    gzip.write(zeros, 0, n)
                    written += n
                }
            }
        }.toByteArray()
        val context = mockk<Context> {
            every { contentResolver.openInputStream(any()) } returns file.inputStream()
            every { stringResource(MR.strings.invalid_backup_file_unknown) } returns "Invalid backup"
        }

        val error = shouldThrow<IOException> {
            BackupProtoReader(context).read(mockk<Uri>()) { _, _ -> }
        }

        error.message shouldBe "Invalid backup"
    }

    // Protobuf has no field 0, so a file of zeros, a common shape of a damaged copy, is no backup.
    @Test
    fun `a zeroed file reads as invalid, not as an empty backup`() = runTest {
        val context = mockk<Context> {
            every { contentResolver.openInputStream(any()) } returns ByteArray(4096).inputStream()
            every { stringResource(MR.strings.invalid_backup_file_unknown) } returns "Invalid backup"
        }

        val error = shouldThrow<IOException> {
            BackupProtoReader(context).read(mockk<Uri>()) { _, _ -> }
        }

        error.message shouldBe "Invalid backup"
    }

    // A misbehaving storage app can hand back no stream, which `!!` turned into a blank error notice.
    @Test
    fun `a backup the storage app gives no stream for fails with the unreadable message`() = runTest {
        val context = mockk<Context> {
            every { contentResolver.openInputStream(any()) } returns null
            every { stringResource(MR.strings.invalid_backup_file_unreadable) } returns "Couldn't open"
        }

        val error = shouldThrow<IOException> {
            BackupProtoReader(context).read(mockk<Uri>()) { _, _ -> }
        }

        error.message shouldBe "Couldn't open"
    }

    @Test
    fun `a truncated backup reads as invalid`() = runTest {
        val entry = ProtoBuf.encodeToByteArray(BackupManga.serializer(), BackupManga(source = 1L, url = "m"))
        val file = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { BackupProtoWriter.writeField(it, 1, entry) }
        }.toByteArray()
        // Cut into the compressed data, past the 8-byte gzip trailer, as an interrupted copy leaves it.
        val truncated = file.copyOf(file.size - 12)
        val context = mockk<Context> {
            every { contentResolver.openInputStream(any()) } returns truncated.inputStream()
            every { stringResource(MR.strings.invalid_backup_file_unknown) } returns "Invalid backup"
        }

        val error = shouldThrow<IOException> {
            BackupProtoReader(context).read(mockk<Uri>()) { _, _ -> }
        }

        error.message shouldBe "Invalid backup"
    }

    /** Ten varint bytes can set the sign bit, which the byte read would reject in okio's own words. */
    @Test
    fun `a negative field length reads as invalid`() = runTest {
        // Field 1, length-delimited, then a length with every bit set.
        val header = byteArrayOf(0x0A) + ByteArray(9) { 0xFF.toByte() } + byteArrayOf(0x01)
        val file = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(header) } }
        val context = mockk<Context> {
            every { contentResolver.openInputStream(any()) } returns file.toByteArray().inputStream()
            every { stringResource(MR.strings.invalid_backup_file_unknown) } returns "Invalid backup"
        }

        val error = shouldThrow<IOException> {
            BackupProtoReader(context).read(mockk<Uri>()) { _, _ -> }
        }

        error.message shouldBe "Invalid backup"
    }
}
