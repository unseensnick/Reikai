package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * Yokai writes an empty memo as zero bytes where Mihon writes "{}" (refs/yokai Memo.kt encodeMemoBytes), so a
 * Yokai backup's entries and chapters read as having no memo rather than failing to restore.
 */
class BackupMemoTest {

    @Serializable
    class YokaiManga(
        @ProtoNumber(1) var source: Long,
        @ProtoNumber(2) var url: String,
        @ProtoNumber(112) var memo: ByteArray = ByteArray(0),
    )

    @Serializable
    class YokaiChapter(
        @ProtoNumber(1) var url: String,
        @ProtoNumber(2) var name: String,
        @ProtoNumber(13) var memo: ByteArray = ByteArray(0),
    )

    @ParameterizedTest
    @EnumSource(Message::class)
    fun `a zero-byte memo restores as an empty memo`(message: Message) {
        message.restoredMemo() shouldBe JsonObject(emptyMap())
    }

    enum class Message {
        ENTRY {
            override fun restoredMemo() = ProtoBuf.decodeFromByteArray(
                BackupManga.serializer(),
                ProtoBuf.encodeToByteArray(YokaiManga.serializer(), YokaiManga(source = 1, url = "/a")),
            ).getMangaImpl().memo
        },
        CHAPTER {
            override fun restoredMemo() = ProtoBuf.decodeFromByteArray(
                BackupChapter.serializer(),
                ProtoBuf.encodeToByteArray(YokaiChapter.serializer(), YokaiChapter(url = "/c", name = "1")),
            ).toChapterImpl().memo
        },
        ;

        abstract fun restoredMemo(): JsonObject
    }
}
