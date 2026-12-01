package eu.kanade.tachiyomi.data.backup

import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCustomInfo
import eu.kanade.tachiyomi.data.backup.models.BackupCustomMangaInfo
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.LegacyCustomInfo
import eu.kanade.tachiyomi.data.backup.models.customInfo
import io.kotest.matchers.shouldBe
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

/**
 * Custom info crosses apps only if the field numbers match byte for byte, so these encode real
 * protobuf. The fork shapes below copy the fields of Komikku's and Yōkai's BackupManga that matter
 * here; decoding one side's bytes as the other's class is exactly what a cross-app restore does.
 */
class BackupCustomInfoWireTest {

    private val proto = ProtoBuf

    private val everyField = BackupCustomInfo(
        title = "My title",
        author = "My author",
        artist = "My artist",
        description = "My description",
        genre = listOf("Action", "Drama"),
        status = 2L,
        thumbnailUrl = "https://example.org/cover.jpg",
    )

    @Test
    fun `a Komikku series restores every custom field`() {
        val bytes = proto.encodeToByteArray(
            KomikkuManga.serializer(),
            KomikkuManga(
                source = 1L,
                url = "/m",
                customStatus = 2,
                customThumbnailUrl = "https://example.org/cover.jpg",
                customTitle = "My title",
                customArtist = "My artist",
                customAuthor = "My author",
                customDescription = "My description",
                customGenre = listOf("Action", "Drama"),
            ),
        )

        proto.decodeFromByteArray(BackupManga.serializer(), bytes).customInfo shouldBe everyField
    }

    @Test
    fun `a Yokai series restores every custom field it writes`() {
        val bytes = proto.encodeToByteArray(
            YokaiManga.serializer(),
            YokaiManga(
                source = 1L,
                url = "/m",
                customStatus = 2,
                customTitle = "My title",
                customGenre = listOf("Action"),
            ),
        )

        proto.decodeFromByteArray(BackupManga.serializer(), bytes).customInfo shouldBe
            BackupCustomInfo(title = "My title", genre = listOf("Action"), status = 2L)
    }

    @Test
    fun `a Yokai series that left its status alone restores no status override`() {
        val bytes = proto.encodeToByteArray(
            YokaiManga.serializer(),
            YokaiManga(source = 1L, url = "/m", customStatus = -1, customTitle = "My title"),
        )

        proto.decodeFromByteArray(BackupManga.serializer(), bytes).customInfo shouldBe
            BackupCustomInfo(title = "My title")
    }

    @Test
    fun `a series written here reads in Komikku with its custom info`() {
        val manga = BackupManga(source = 1L, url = "/m").apply { customInfo = everyField }

        val komikku = proto.decodeFromByteArray(
            KomikkuManga.serializer(),
            proto.encodeToByteArray(BackupManga.serializer(), manga),
        )

        komikku shouldBe KomikkuManga(
            source = 1L,
            url = "/m",
            customStatus = 2,
            customThumbnailUrl = "https://example.org/cover.jpg",
            customTitle = "My title",
            customArtist = "My artist",
            customAuthor = "My author",
            customDescription = "My description",
            customGenre = listOf("Action", "Drama"),
        )
    }

    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `an entry keeps every custom field through a round trip`(type: WireType) {
        type.roundTrip(proto, everyField) shouldBe everyField
    }

    @Test
    fun `an entry without custom info reads as none`() {
        BackupManga(source = 1L, url = "/m").customInfo shouldBe null
    }

    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `an old Reikai backup's root-list custom info reaches its entry`(type: WireType) {
        type.oldRootListFold(this) shouldBe everyField
    }

    @Test
    fun `an old entry names its series by source and address`() {
        val legacy =
            LegacyCustomInfo(listOf(BackupCustomMangaInfo(source = 2L, url = "/m", title = "Other")), emptyList())

        legacy.applyTo(BackupManga(source = 1L, url = "/m")).customInfo shouldBe null
    }

    @Test
    fun `custom info on the series wins over an old root entry for it`() {
        val legacy =
            LegacyCustomInfo(listOf(BackupCustomMangaInfo(source = 1L, url = "/m", title = "Old")), emptyList())
        val manga = BackupManga(source = 1L, url = "/m").apply { customInfo = BackupCustomInfo(author = "New") }

        legacy.applyTo(manga).customInfo shouldBe BackupCustomInfo(author = "New")
    }

    // Written by the 0.3.x mirrors below, not by the production models, so renumbering one of those fails here.
    private fun <T> decodeOldBackup(serializer: KSerializer<T>, old: T) =
        proto.decodeFromByteArray(Backup.serializer(), proto.encodeToByteArray(serializer, old))

    private fun legacyOf(backup: Backup) = LegacyCustomInfo(backup.backupCustomMangaInfo, backup.backupCustomNovelInfo)

    /** Komikku's BackupManga, cut to the identity and custom-info fields. */
    @Serializable
    data class KomikkuManga(
        @ProtoNumber(1) val source: Long,
        @ProtoNumber(2) val url: String,
        @ProtoNumber(602) val customStatus: Int = 0,
        @ProtoNumber(603) val customThumbnailUrl: String? = null,
        @ProtoNumber(800) val customTitle: String? = null,
        @ProtoNumber(801) val customArtist: String? = null,
        @ProtoNumber(802) val customAuthor: String? = null,
        @ProtoNumber(804) val customDescription: String? = null,
        @ProtoNumber(805) val customGenre: List<String>? = null,
    )

    /** Yōkai's BackupManga, cut the same way. It has no 603. */
    @Serializable
    data class YokaiManga(
        @ProtoNumber(1) val source: Long,
        @ProtoNumber(2) val url: String,
        @ProtoNumber(602) val customStatus: Int = 0,
        @ProtoNumber(800) val customTitle: String? = null,
        @ProtoNumber(801) val customArtist: String? = null,
        @ProtoNumber(802) val customAuthor: String? = null,
        @ProtoNumber(804) val customDescription: String? = null,
        @ProtoNumber(805) val customGenre: List<String>? = null,
    )

    /** A Reikai 0.3.x manga backup as v0.3.2 wrote it, cut to its entries and its custom info list (713). */
    @Serializable
    data class OldMangaBackup(
        @ProtoNumber(1) val manga: List<OldEntry<Long>>,
        @ProtoNumber(713) val customInfo: List<OldCustomInfo<Long>>,
    )

    /** The same for novels: entries at 700, custom info at 714. */
    @Serializable
    data class OldNovelBackup(
        @ProtoNumber(700) val novels: List<OldEntry<String>>,
        @ProtoNumber(714) val customInfo: List<OldCustomInfo<String>>,
    )

    @Serializable
    data class OldEntry<S>(@ProtoNumber(1) val source: S, @ProtoNumber(2) val url: String)

    /** v0.3.2's BackupCustomMangaInfo and BackupCustomNovelInfo, which differ only in the source's type. */
    @Serializable
    data class OldCustomInfo<S>(
        @ProtoNumber(1) val source: S,
        @ProtoNumber(2) val url: String,
        @ProtoNumber(3) val title: String? = null,
        @ProtoNumber(4) val author: String? = null,
        @ProtoNumber(5) val artist: String? = null,
        @ProtoNumber(6) val description: String? = null,
        @ProtoNumber(7) val genre: List<String> = emptyList(),
        @ProtoNumber(8) val status: Long? = null,
        @ProtoNumber(9) val thumbnailUrl: String? = null,
    )

    enum class WireType {
        MANGA {
            override fun roundTrip(proto: ProtoBuf, info: BackupCustomInfo): BackupCustomInfo? {
                val manga = BackupManga(source = 1L, url = "/m").apply { customInfo = info }
                return proto.decodeFromByteArray(
                    BackupManga.serializer(),
                    proto.encodeToByteArray(BackupManga.serializer(), manga),
                ).customInfo
            }

            override fun oldRootListFold(test: BackupCustomInfoWireTest): BackupCustomInfo? {
                val backup = test.decodeOldBackup(
                    OldMangaBackup.serializer(),
                    OldMangaBackup(listOf(OldEntry(1L, "/m")), listOf(oldEveryField(1L, "/m"))),
                )
                return test.legacyOf(backup).applyTo(backup.backupManga.single()).customInfo
            }
        },
        NOVEL {
            override fun roundTrip(proto: ProtoBuf, info: BackupCustomInfo): BackupCustomInfo? {
                val novel = BackupNovel(source = "src", url = "/n").apply { customInfo = info }
                return proto.decodeFromByteArray(
                    BackupNovel.serializer(),
                    proto.encodeToByteArray(BackupNovel.serializer(), novel),
                ).customInfo
            }

            override fun oldRootListFold(test: BackupCustomInfoWireTest): BackupCustomInfo? {
                val backup = test.decodeOldBackup(
                    OldNovelBackup.serializer(),
                    OldNovelBackup(listOf(OldEntry("src", "/n")), listOf(oldEveryField("src", "/n"))),
                )
                return test.legacyOf(backup).applyTo(backup.backupNovels.single()).customInfo
            }
        },
        ;

        abstract fun roundTrip(proto: ProtoBuf, info: BackupCustomInfo): BackupCustomInfo?

        protected fun <S> oldEveryField(source: S, url: String) = OldCustomInfo(
            source = source,
            url = url,
            title = "My title",
            author = "My author",
            artist = "My artist",
            description = "My description",
            genre = listOf("Action", "Drama"),
            status = 2L,
            thumbnailUrl = "https://example.org/cover.jpg",
        )

        /** An old Reikai backup's root-list custom info, decoded and folded onto its one entry. */
        abstract fun oldRootListFold(test: BackupCustomInfoWireTest): BackupCustomInfo?
    }
}
