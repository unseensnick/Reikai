package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupGlossaryFields
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.library.StoredType
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.FakeNovelTranslationSettings
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NovelTranslationSettings

/** A series' glossary and a novel's own translation settings through a backup, both types. */
class TranslationBackupTest {

    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `a glossary comes back from a backup onto the restored entry, keeping the device's entries`(type: WireType) =
        runTest {
            val written = FakeGlossaryRepository().apply {
                put(type.stored, 1, GlossaryTerm("레온", "Leon", "character"))
                put(type.stored, 1, GlossaryTerm("미라", "Mira", learned = true))
            }
            val backup = type.backup()
            TranslationBackup(
                written,
                FakeNovelTranslationSettings(),
            ).writeGlossary(listOf(1L to backup), type.stored) {
                it
            }
            val device = FakeGlossaryRepository().apply { put(type.stored, 9, GlossaryTerm("레온", "Reon")) }

            TranslationBackup(
                device,
                FakeNovelTranslationSettings(),
            ).restoreGlossary(type.afterTheWire(backup), type.stored, 9)

            device.terms(type.stored, 9).sortedBy { it.source } shouldBe listOf(
                GlossaryTerm("레온", "Reon"),
                GlossaryTerm("미라", "Mira", learned = true),
            )
        }

    @Test
    fun `a novel's translation settings fill only what the device has not set`() = runTest {
        val written = FakeNovelTranslationSettings().apply {
            stored[1] = NovelTranslationSettings("p", true, "old", mapOf("/a" to "theirs", "/b" to "theirs"))
        }
        val backup = BackupNovel(source = "src", url = "/n")
        TranslationBackup(FakeGlossaryRepository(), written).writeNovelSettings(listOf(1L to backup)) { it }
        val device = FakeNovelTranslationSettings().apply {
            stored[9] = NovelTranslationSettings(epoch = "mine", chapterEpochs = mapOf("/a" to "mine"))
        }

        TranslationBackup(
            FakeGlossaryRepository(),
            device,
        ).restoreNovelSettings(WireType.NOVEL.afterTheWire(backup) as BackupNovel, 9)

        device.stored[9] shouldBe NovelTranslationSettings("p", true, "mine", mapOf("/a" to "mine", "/b" to "theirs"))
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
