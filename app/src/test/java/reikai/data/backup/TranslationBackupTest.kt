package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupGlossaryTerm
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupTranslationFields
import eu.kanade.tachiyomi.data.backup.models.BackupTranslationSettings
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.db.PassThroughTransactions
import reikai.domain.entry.EntryId
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeEpochFiles
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.translationBackup
import reikai.translate.SeriesEpochs
import reikai.translate.SeriesTranslationSettings
import reikai.translate.TranslatedSeries

/** A series' glossary and its own translation settings through a backup, both types. */
class TranslationBackupTest {

    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `a glossary comes back from a backup onto the restored entry, keeping the device's entries`(type: WireType) =
        runTest {
            val written = FakeGlossaryRepository().apply {
                put(type.stored, 1, GlossaryTerm("레온", "Leon", "character"))
                put(type.stored, 1, GlossaryTerm("미라", "Mira", learned = true, uses = 2))
                put(type.stored, 1, GlossaryTerm("카이", "Kai", locked = true))
            }
            val backup = type.backup()
            translationBackup(written, FakeEntryTranslationSettings()).write(listOf(1L to backup), type.stored) { it }
            val device = FakeGlossaryRepository().apply { put(type.stored, 9, GlossaryTerm("레온", "Reon")) }

            translationBackup(device, FakeEntryTranslationSettings())
                .restore(type.afterTheWire(backup), TranslatedSeries(EntryId.of(type.stored, 9), "src", "/s"))

            device.terms(type.stored, 9).sortedBy { it.source } shouldBe listOf(
                GlossaryTerm("레온", "Reon"),
                GlossaryTerm("미라", "Mira", learned = true, uses = 2),
                GlossaryTerm("카이", "Kai", locked = true),
            )
        }

    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `a series' translation settings fill only what the device has not set, and never its epochs`(
        type: WireType,
    ) = runTest {
        val written = FakeEntryTranslationSettings().apply {
            stored(type.stored)[1] = EntryTranslationSettings(
                "p",
                learnNames = false,
                "old",
                mapOf("/a" to "theirs", "/b" to "theirs"),
                "ja",
                fixEnglish = true,
                groupFix = mapOf("g" to false, "h" to true),
                chapterFix = mapOf("/a" to true),
                improvePromptId = "w",
                pageKinds = "SFX",
                chapterKeyedAs = mapOf("/a" to "/old"),
            )
        }
        val backup = type.backup()
        translationBackup(FakeGlossaryRepository(), written)
            .write(listOf(1L to backup), type.stored) { it }
        val device = FakeEntryTranslationSettings().apply {
            stored(type.stored)[9] = EntryTranslationSettings(groupFix = mapOf("g" to true))
        }
        // The epochs a cleared database lost, which the folder kept
        val owner = TranslatedSeries(EntryId.of(type.stored, 9), "src", "/s")
        val folder = FakeEpochFiles().apply {
            kept[owner] = SeriesEpochs("folder's", mapOf("/a" to "mine", "/c" to "folder's"))
        }

        translationBackup(FakeGlossaryRepository(), device, folder)
            .restore(type.afterTheWire(backup), owner)
        val legacy = SeriesTranslationSettings(device, folder, PassThroughTransactions).legacyEpochs(owner)

        val expected = EntryTranslationSettings(
            "p",
            learnNames = false,
            null,
            emptyMap(),
            "ja",
            fixEnglish = true,
            groupFix = mapOf("g" to true, "h" to true),
            chapterFix = mapOf("/a" to true),
            improvePromptId = "w",
            pageKinds = "SFX",
            // Where a moved chapter was keyed is no epoch, so it comes back whatever the folder holds
            chapterKeyedAs = mapOf("/a" to "/old"),
        )
        device.stored(type.stored)[9] shouldBe expected
        // The folder's own epochs find what it keeps, and nothing writes them anywhere any more
        val kept = SeriesEpochs("folder's", mapOf("/a" to "mine", "/c" to "folder's"))
        legacy shouldBe kept.copy(keyedAs = mapOf("/a" to "/old"))
        folder.kept[owner] shouldBe kept
    }

    // A reinstall: the database is empty and the storage folder still holds the series as before a retranslate it
    // never took, with no epochs file; the backup says whether its epochs were newer than that folder's
    @ParameterizedTest(name = "{0}, folder behind {1}: epoch {2}")
    @CsvSource("MANGA, true, renewed", "NOVEL, true, renewed", "MANGA, false, ", "NOVEL, false, ")
    fun `a backup taken while the folder lagged brings its epochs back over the folder's`(
        type: WireType,
        behind: Boolean,
        expected: String?,
    ) = runTest {
        val written = FakeEntryTranslationSettings().apply {
            stored(type.stored)[1] = EntryTranslationSettings(epoch = "renewed")
            setFolderBehind(type.stored, 1, behind)
        }
        val backup = type.backup()
        translationBackup(FakeGlossaryRepository(), written)
            .write(listOf(1L to backup), type.stored) { it }
        val device = FakeEntryTranslationSettings()
        val owner = TranslatedSeries(EntryId.of(type.stored, 9), "src", "/s")
        val folder = FakeEpochFiles().apply { kept[owner] = SeriesEpochs() }

        translationBackup(FakeGlossaryRepository(), device, folder)
            .restore(type.afterTheWire(backup), owner)
        val legacy = SeriesTranslationSettings(device, folder, PassThroughTransactions).legacyEpochs(owner)

        (device.stored(type.stored)[9]?.epoch to legacy?.epoch) shouldBe (expected to expected)
        folder.kept[owner] shouldBe SeriesEpochs()
    }

    @ParameterizedTest
    @CsvSource(
        // A backup from before the wording had its own field kept it in the prompt
        "MANGA, fix, mine, fix",
        "NOVEL, fix, mine, fix",
        "MANGA, translate, mine, ",
        "NOVEL, translate, mine, ",
    )
    fun `an older backup's rewrite prompt restores as the series' Improve English wording`(
        type: WireType,
        backupPrompt: String,
        expectedPrompt: String,
        expectedImprove: String?,
    ) = runTest {
        val backup = type.backup()
        backup.translationSettings = BackupTranslationSettings(backupPrompt)
        val device = FakeEntryTranslationSettings().apply {
            stored(type.stored)[9] = EntryTranslationSettings("mine")
        }

        translationBackup(FakeGlossaryRepository(), device).restore(
            type.afterTheWire(backup),
            TranslatedSeries(EntryId.of(type.stored, 9), "src", "/s"),
        )

        val restored = device.stored(type.stored).getValue(9)
        (restored.promptId to restored.improvePromptId) shouldBe (expectedPrompt to expectedImprove)
    }

    // A backup written before field 11 holds no kinds, so the series follows the global Text to translate
    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `a backup from before a series' own page kinds restores it following the global ones`(type: WireType) =
        runTest {
            val backup = type.backup()
            backup.translationSettings = BackupTranslationSettings("p")
            val device = FakeEntryTranslationSettings()

            translationBackup(FakeGlossaryRepository(), device).restore(
                type.afterTheWire(backup),
                TranslatedSeries(EntryId.of(type.stored, 9), "src", "/s"),
            )

            device.stored(type.stored).getValue(9).pageKinds shouldBe null
        }

    // Read as a message holding only these fields, so a renumbered field on either model reads as missing
    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `the glossary and settings fields keep their numbers on the wire`(type: WireType) {
        val written = type.backup().apply {
            glossary =
                listOf(BackupGlossaryTerm("s", "t", "k", true, false, 3), BackupGlossaryTerm("u", "v", locked = true))
            translationSettings = BackupTranslationSettings(
                "p", false, "e",
                mapOf(
                    "/c" to "ce",
                ),
                "ja", true, mapOf("g" to true), mapOf("/c" to false), "w", true, "SPEECH", mapOf("/c" to "/old"),
                mapOf("/c" to "e/c"),
            )
        }

        ProtoBuf.decodeFromByteArray(PinnedEntry.serializer(), type.encode(written)) shouldBe PinnedEntry(
            listOf(PinnedTerm("s", "t", "k", true, false, 3), PinnedTerm("u", "v", locked = true)),
            PinnedSettings(
                "p", false, "e",
                mapOf(
                    "/c" to "ce",
                ),
                "ja", true, mapOf("g" to true), mapOf("/c" to false), "w", true, "SPEECH", mapOf("/c" to "/old"),
                mapOf("/c" to "e/c"),
            ),
        )
    }

    // None ticked is an empty set, kept apart from null, which follows the global one: both must cross the wire as written
    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `a series' empty page kinds cross the wire as empty, not as following the global ones`(type: WireType) {
        val written = type.backup().apply { translationSettings = BackupTranslationSettings(pageKinds = "") }

        type.afterTheWire(written).translationSettings?.pageKinds shouldBe ""
    }

    @Serializable
    private data class PinnedEntry(
        @ProtoNumber(710) val glossary: List<PinnedTerm>,
        @ProtoNumber(711) val settings: PinnedSettings,
    )

    @Serializable
    private data class PinnedTerm(
        @ProtoNumber(1) val source: String,
        @ProtoNumber(2) val target: String,
        // A field at its default is left off the wire, as the backup's own term leaves it
        @ProtoNumber(3) val kind: String = "",
        @ProtoNumber(4) val learned: Boolean = false,
        @ProtoNumber(5) val locked: Boolean = false,
        @ProtoNumber(6) val uses: Int? = null,
    )

    @Serializable
    private data class PinnedSettings(
        @ProtoNumber(1) val promptId: String,
        @ProtoNumber(2) val learnNames: Boolean,
        @ProtoNumber(3) val epoch: String,
        @ProtoNumber(4) val chapterEpochs: Map<String, String>,
        @ProtoNumber(5) val sourceLanguage: String,
        @ProtoNumber(6) val fixEnglish: Boolean,
        @ProtoNumber(7) val groupFix: Map<String, Boolean>,
        @ProtoNumber(8) val chapterFix: Map<String, Boolean>,
        @ProtoNumber(9) val improvePromptId: String,
        @ProtoNumber(10) val folderBehind: Boolean,
        @ProtoNumber(11) val pageKinds: String,
        @ProtoNumber(12) val chapterKeyedAs: Map<String, String>,
        @ProtoNumber(13) val chapterKeyedEpochs: Map<String, String>,
    )

    enum class WireType(val stored: StoredType) {
        MANGA(StoredType.MANGA) {
            override fun backup() = BackupManga(source = 1L, url = "/m")

            override fun afterTheWire(backup: BackupTranslationFields) =
                ProtoBuf.decodeFromByteArray(BackupManga.serializer(), encode(backup))

            override fun encode(backup: BackupTranslationFields) =
                ProtoBuf.encodeToByteArray(BackupManga.serializer(), backup as BackupManga)
        },
        NOVEL(StoredType.NOVELS) {
            override fun backup() = BackupNovel(source = "src", url = "/n")

            override fun afterTheWire(backup: BackupTranslationFields) =
                ProtoBuf.decodeFromByteArray(BackupNovel.serializer(), encode(backup))

            override fun encode(backup: BackupTranslationFields) =
                ProtoBuf.encodeToByteArray(BackupNovel.serializer(), backup as BackupNovel)
        },
        ;

        abstract fun backup(): BackupTranslationFields

        abstract fun afterTheWire(backup: BackupTranslationFields): BackupTranslationFields

        abstract fun encode(backup: BackupTranslationFields): ByteArray
    }
}
