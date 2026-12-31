package reikai.data.backup

import io.kotest.matchers.shouldBe
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.api.Test

/** The checks before a restore read every entry, so one unreadable date must not refuse the whole file there. */
@OptIn(ExperimentalSerializationApi::class)
class DamagedTrackerDateTest {

    @Test
    fun `a manga entry with an unreadable tracker date is still scanned`() {
        val entry = ProtoBuf.encodeToByteArray(
            DamagedManga.serializer(),
            DamagedManga(1L, "a", listOf(DamagedTrack(syncId = 3, score = 14f, startDate = "not a date"))),
        )

        ProtoBuf.scannedManga(entry).trackerIds shouldBe listOf(3L)
        ProtoBuf.mangaScaleEvidence(entry).trackScores shouldBe listOf(3L to 14.0)
    }

    @Test
    fun `a novel entry with an unreadable tracker date is still scanned`() {
        val entry = ProtoBuf.encodeToByteArray(
            DamagedNovel.serializer(),
            DamagedNovel("s", "a", listOf(DamagedNovelTrack(trackerId = 3L, score = 14.0, startedOn = "not a date"))),
        )

        ProtoBuf.scannedNovel(entry).trackerIds shouldBe listOf(3L)
        ProtoBuf.novelTrackScores(entry) shouldBe listOf(3L to 14.0)
    }

    @Serializable
    private class DamagedTrack(
        @ProtoNumber(1) val syncId: Int,
        @ProtoNumber(8) val score: Float,
        @ProtoNumber(101) val startDate: String,
    )

    @Serializable
    private class DamagedManga(
        @ProtoNumber(1) val source: Long,
        @ProtoNumber(2) val url: String,
        @ProtoNumber(18) val tracking: List<DamagedTrack>,
    )

    @Serializable
    private class DamagedNovelTrack(
        @ProtoNumber(1) val trackerId: Long,
        @ProtoNumber(8) val score: Double,
        @ProtoNumber(13) val startedOn: String,
    )

    @Serializable
    private class DamagedNovel(
        @ProtoNumber(1) val source: String,
        @ProtoNumber(2) val url: String,
        @ProtoNumber(22) val tracking: List<DamagedNovelTrack>,
    )
}
