package reikai.data.backup

import eu.kanade.tachiyomi.data.backup.models.BackupCharacterFields
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupNovel
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.domain.character.CharacterSheet
import reikai.domain.character.FakeCharacterRepository
import reikai.domain.character.SheetCharacter
import reikai.domain.character.SheetRelation
import reikai.domain.library.StoredType

/** A series' sheet written into a backup, over the wire, and handed to the carry on restore, both types. */
class CharacterBackupTest {

    private val sheet = CharacterSheet(
        listOf(SheetCharacter(7, "Mira", "Mi", "Healer"), SheetCharacter(3, "Leon", "", "")),
        listOf(SheetRelation(7, 3, "sister"), SheetRelation(3, 7, "brother")),
    )

    @ParameterizedTest
    @EnumSource(WireType::class)
    fun `a sheet comes back from a backup with its relations`(type: WireType) = runTest {
        val written = type.backup()
        listOf(1L to written).writeCharacters(type.stored, FakeCharacterRepository(sheet), { it })
        val repository = FakeCharacterRepository()

        type.afterTheWire(written).restoreCharacters(type.stored, repository, entryId = 9)

        val (entryId, carried) = repository.carried.single()
        val expected = sheet.toPortable()
        (entryId to carried.characters) shouldBe (9L to expected.characters)
        carried.relations.toSet() shouldBe expected.relations.toSet()
    }

    enum class WireType(val stored: StoredType) {
        MANGA(StoredType.MANGA) {
            override fun backup() = BackupManga(source = 1L, url = "/m")

            override fun afterTheWire(backup: BackupCharacterFields) = ProtoBuf.decodeFromByteArray(
                BackupManga.serializer(),
                ProtoBuf.encodeToByteArray(BackupManga.serializer(), backup as BackupManga),
            )
        },
        NOVEL(StoredType.NOVELS) {
            override fun backup() = BackupNovel(source = "src", url = "/n")

            override fun afterTheWire(backup: BackupCharacterFields) = ProtoBuf.decodeFromByteArray(
                BackupNovel.serializer(),
                ProtoBuf.encodeToByteArray(BackupNovel.serializer(), backup as BackupNovel),
            )
        },
        ;

        abstract fun backup(): BackupCharacterFields

        abstract fun afterTheWire(backup: BackupCharacterFields): BackupCharacterFields
    }
}
