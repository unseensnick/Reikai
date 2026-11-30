package reikai.domain.backup

import io.kotest.matchers.shouldBe
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class KitsuBackupScoreScaleTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    fun `a restored score is put on Kitsu's native scale`(
        case: String,
        marked: Boolean,
        tracks: List<Pair<Long, Double>>,
        writer: BackupWriterFields,
        tracker: Long,
        score: Double,
        expected: Double,
    ) {
        KitsuBackupScoreScale.of(nativeScaleMarked = marked, tracks, writer).restore(tracker, score) shouldBe expected
    }

    private companion object {
        const val KITSU = 3L
        const val ANILIST = 2L

        val NONE = BackupWriterFields()

        // The fields each app writes on a library entry, from its refs/ clone.
        val MIHON_CURRENT = BackupWriterFields(initialized = true, nextUpdate = true)
        val MIHON_021 = BackupWriterFields(initialized = true)
        val TACHIYOMI_SY = BackupWriterFields(initialized = true, syncScaffold = true, nextUpdate = true)
        val KOMIKKU = BackupWriterFields(initialized = true, syncScaffold = true)

        fun case(
            name: String,
            tracks: List<Pair<Long, Double>>,
            score: Double,
            expected: Double,
            writer: BackupWriterFields = NONE,
            marked: Boolean = false,
            tracker: Long = KITSU,
        ): Arguments = Arguments.of(name, marked, tracks, writer, tracker, score, expected)

        @JvmStatic
        fun cases() = listOf(
            case(
                "a backup marked as native scale keeps its Kitsu scores",
                listOf(KITSU to 7.5),
                7.5,
                7.5,
                marked = true,
            ),
            case(
                "an unmarked backup's half-step Kitsu score is doubled",
                listOf(KITSU to 7.5, KITSU to 4.0),
                7.5,
                15.0,
            ),
            case(
                "a half-step Kitsu score is doubled whatever wrote the backup",
                listOf(KITSU to 7.5, KITSU to 4.0),
                4.0,
                8.0,
                MIHON_CURRENT,
            ),
            case(
                "a Kitsu score above 10 is native whatever wrote the backup",
                listOf(KITSU to 4.0, KITSU to 16.0),
                4.0,
                4.0,
                KOMIKKU,
            ),
            case("a whole Kitsu score from a backup no field dates is doubled", listOf(KITSU to 4.0), 4.0, 8.0),
            // 10 was the top of the old scale, so a backup topping out there is still on it.
            case(
                "a Kitsu score of exactly 10 from a backup no field dates is doubled",
                listOf(KITSU to 10.0),
                10.0,
                20.0,
            ),
            case("a current Mihon backup keeps its whole Kitsu scores", listOf(KITSU to 4.0), 4.0, 4.0, MIHON_CURRENT),
            case("a Mihon 0.21 backup keeps its whole Kitsu scores", listOf(KITSU to 4.0), 4.0, 4.0, MIHON_021),
            case("a TachiyomiSY backup keeps its whole Kitsu scores", listOf(KITSU to 4.0), 4.0, 4.0, TACHIYOMI_SY),
            case("a Komikku backup's whole Kitsu score is doubled", listOf(KITSU to 4.0), 4.0, 8.0, KOMIKKU),
            case(
                "another tracker's score above 10 says nothing about Kitsu's scale",
                listOf(KITSU to 4.0, ANILIST to 85.0),
                4.0,
                8.0,
            ),
            case("an unset Kitsu score stays unset", listOf(KITSU to 0.0), 0.0, 0.0),
            case(
                "an unmarked backup leaves other trackers' scores alone",
                listOf(KITSU to 4.0, ANILIST to 7.5),
                7.5,
                7.5,
                tracker = ANILIST,
            ),
        )
    }
}
