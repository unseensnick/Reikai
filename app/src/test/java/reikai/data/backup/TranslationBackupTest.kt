package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupGlossaryFields
import eu.kanade.tachiyomi.data.backup.models.BackupGlossaryTerm
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupTranslationSettings
import eu.kanade.tachiyomi.data.backup.models.BackupTranslationSettingsFields
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import org.junit.jupiter.api.Test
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
            translationBackup(
                written,
                FakeEntryTranslationSettings(),
            ).writeGlossary(listOf(1L to backup), type.stored) {
                it
            }
            val device = FakeGlossaryRepository().apply { put(type.stored, 9, GlossaryTerm("레온", "Reon")) }

            translationBackup(device, FakeEntryTranslationSettings())
                .restoreGlossary(type.afterTheWire(backup), type.stored, 9)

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
            )
        }
        val backup = type.backup()
        translationBackup(FakeGlossaryRepository(), written)
            .writeSettings(listOf(1L to backup as BackupTranslationSettingsFields), type.stored) { it }
        val device = FakeEntryTranslationSettings().apply {
            stored(type.stored)[9] = EntryTranslationSettings(groupFix = mapOf("g" to true))
        }
        // The epochs a cleared database lost, which the folder kept
        val owner = TranslatedSeries(EntryId.of(type.stored, 9), "src", "/s")
        val folder = FakeEpochFiles().apply {
            kept[owner] = SeriesEpochs("folder's", mapOf("/a" to "mine", "/c" to "folder's"))
        }

        translationBackup(FakeGlossaryRepository(), device, folder)
            .restoreSettings(type.afterTheWire(backup) as BackupTranslationSettingsFields, owner)
        // Matched up with the folder at the series' next read, not by the restore
        val _ = SeriesTranslationSettings(device, folder, PassThroughTransactions).matched(owner) { 0 }

        val expected = EntryTranslationSettings(
            "p",
            learnNames = false,
            "folder's",
            mapOf("/a" to "mine", "/c" to "folder's"),
            "ja",
            fixEnglish = true,
            groupFix = mapOf("g" to true, "h" to true),
            chapterFix = mapOf("/a" to true),
            improvePromptId = "w",
        )
        device.stored(type.stored)[9] shouldBe expected
        folder.kept[owner] shouldBe SeriesEpochs(expected.epoch, expected.chapterEpochs)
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
            .writeSettings(listOf(1L to backup as BackupTranslationSettingsFields), type.stored) { it }
        val device = FakeEntryTranslationSettings()
        val owner = TranslatedSeries(EntryId.of(type.stored, 9), "src", "/s")
        val folder = FakeEpochFiles().apply { kept[owner] = SeriesEpochs() }

        translationBackup(FakeGlossaryRepository(), device, folder)
            .restoreSettings(type.afterTheWire(backup) as BackupTranslationSettingsFields, owner)
        val _ = SeriesTranslationSettings(device, folder, PassThroughTransactions).matched(owner) { 0 }

        device.stored(type.stored)[9]?.epoch shouldBe expected
        folder.kept[owner] shouldBe SeriesEpochs(expected)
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
        (backup as BackupTranslationSettingsFields).translationSettings = BackupTranslationSettings(backupPrompt)
        val device = FakeEntryTranslationSettings().apply {
            stored(type.stored)[9] = EntryTranslationSettings("mine")
        }

        translationBackup(FakeGlossaryRepository(), device).restoreSettings(
            type.afterTheWire(backup) as BackupTranslationSettingsFields,
            TranslatedSeries(EntryId.of(type.stored, 9), "src", "/s"),
        )

        val restored = device.stored(type.stored).getValue(9)
        (restored.promptId to restored.improvePromptId) shouldBe (expectedPrompt to expectedImprove)
    }

    @Test
    fun `the glossary and settings fields keep their numbers on the wire`() {
        val written = BackupManga(source = 1L, url = "/m").apply {
            glossary =
                listOf(BackupGlossaryTerm("s", "t", "k", true, false, 3), BackupGlossaryTerm("u", "v", locked = true))
            translationSettings = BackupTranslationSettings(
                "p", false, "e", mapOf("/c" to "ce"), "ja", true, mapOf("g" to true), mapOf("/c" to false), "w",
            )
        }
        val pinned = PinnedEntry(
            1L,
            "/m",
            listOf(PinnedTerm("s", "t", "k", true, false, 3), PinnedTerm("u", "v", locked = true)),
            PinnedSettings(
                "p", false, "e", mapOf("/c" to "ce"), "ja", true, mapOf("g" to true), mapOf("/c" to false), "w",
            ),
        )

        val readAsPinned = ProtoBuf.decodeFromByteArray(
            PinnedEntry.serializer(),
            ProtoBuf.encodeToByteArray(BackupManga.serializer(), written),
        )
        val readAsBackup = ProtoBuf.decodeFromByteArray(
            BackupManga.serializer(),
            ProtoBuf.encodeToByteArray(PinnedEntry.serializer(), pinned),
        )

        readAsPinned shouldBe pinned
        (readAsBackup.glossary.map { it.toTerm() } to readAsBackup.translationSettings?.toSettings()) shouldBe
            (written.glossary.map { it.toTerm() } to written.translationSettings?.toSettings())
    }

    /** The numbers a backup already written carries: 710 and 711 on the entry, then each field's own. */
    @Serializable
    private data class PinnedEntry(
        @ProtoNumber(1) val source: Long,
        @ProtoNumber(2) val url: String,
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
    )
    enum class WireType(val stored: StoredType) {
        MANGA(StoredType.MANGA) {
            override fun backup() = BackupManga(source = 1L, url = "/m")

            override fun afterTheWire(backup: BackupGlossaryFields) = ProtoBuf.decodeFromByteArray(
                BackupManga.serializer(),
                ProtoBuf.encodeToByteArray(BackupManga.serializer(), backup as BackupManga),
            )
        },
        NOVEL(StoredType.NOVELS) {
            override fun backup() = BackupNovel(source = "src", url = "/n")

            override fun afterTheWire(backup: BackupGlossaryFields) = ProtoBuf.decodeFromByteArray(
                BackupNovel.serializer(),
                ProtoBuf.encodeToByteArray(BackupNovel.serializer(), backup as BackupNovel),
            )
        },
        ;

        abstract fun backup(): BackupGlossaryFields

        abstract fun afterTheWire(backup: BackupGlossaryFields): BackupGlossaryFields
    }
}
