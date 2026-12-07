package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupGlossaryFields
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import eu.kanade.tachiyomi.data.backup.models.BackupTranslationSettingsFields
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.GlossaryTerm

/** A series' glossary and its own translation settings through a backup, both types. */
class TranslationBackupTest {

    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `a glossary comes back from a backup onto the restored entry, keeping the device's entries`(type: WireType) =
        runTest {
            val written = FakeGlossaryRepository().apply {
                put(type.stored, 1, GlossaryTerm("레온", "Leon", "character"))
                put(type.stored, 1, GlossaryTerm("미라", "Mira", learned = true, uses = 2))
            }
            val backup = type.backup()
            TranslationBackup(
                written,
                FakeEntryTranslationSettings(),
            ).writeGlossary(listOf(1L to backup), type.stored) {
                it
            }
            val device = FakeGlossaryRepository().apply { put(type.stored, 9, GlossaryTerm("레온", "Reon")) }

            TranslationBackup(
                device,
                FakeEntryTranslationSettings(),
            ).restoreGlossary(type.afterTheWire(backup), type.stored, 9)

            device.terms(type.stored, 9).sortedBy { it.source } shouldBe listOf(
                GlossaryTerm("레온", "Reon"),
                GlossaryTerm("미라", "Mira", learned = true, uses = 2),
            )
        }

    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `a series' translation settings fill only what the device has not set`(type: WireType) = runTest {
        val written = FakeEntryTranslationSettings().apply {
            stored(type.stored)[1] = EntryTranslationSettings(
                "p",
                true,
                "old",
                mapOf("/a" to "theirs", "/b" to "theirs"),
                "ja",
                fixEnglish = true,
                groupFix = mapOf("g" to false, "h" to true),
                chapterFix = mapOf("/a" to true),
            )
        }
        val backup = type.backup()
        TranslationBackup(FakeGlossaryRepository(), written)
            .writeSettings(listOf(1L to backup as BackupTranslationSettingsFields), type.stored) { it }
        val device = FakeEntryTranslationSettings().apply {
            stored(type.stored)[9] = EntryTranslationSettings(
                epoch = "mine",
                chapterEpochs = mapOf("/a" to "mine"),
                groupFix = mapOf("g" to true),
            )
        }

        TranslationBackup(FakeGlossaryRepository(), device)
            .restoreSettings(type.afterTheWire(backup) as BackupTranslationSettingsFields, type.stored, 9)

        device.stored(type.stored)[9] shouldBe EntryTranslationSettings(
            "p",
            true,
            "mine",
            mapOf("/a" to "mine", "/b" to "theirs"),
            "ja",
            fixEnglish = true,
            groupFix = mapOf("g" to true, "h" to true),
            chapterFix = mapOf("/a" to true),
        )
    }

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
