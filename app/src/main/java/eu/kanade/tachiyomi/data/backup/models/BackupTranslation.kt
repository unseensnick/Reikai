// A series' translation glossary, on BackupManga and BackupNovel alike at 710, and a novel's own translation
// settings at BackupNovel 711. API keys are not here: they are private settings, carried with Private settings.
package eu.kanade.tachiyomi.data.backup.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import reikai.domain.translate.GlossaryTerm
import reikai.domain.translate.NovelTranslationSettings

@Serializable
class BackupGlossaryTerm(
    @ProtoNumber(1) var source: String,
    @ProtoNumber(2) var target: String,
    @ProtoNumber(3) var kind: String = "",
    @ProtoNumber(4) var learned: Boolean = false,
    @ProtoNumber(5) var locked: Boolean = false,
) {
    fun toTerm() = GlossaryTerm(source, target, kind, learned, locked)
}

fun GlossaryTerm.toBackup() = BackupGlossaryTerm(source, target, kind, learned, locked)

/** The glossary a series carries, on BackupManga and BackupNovel alike at 710. */
interface BackupGlossaryFields {
    var glossary: List<BackupGlossaryTerm>
}

@Serializable
class BackupNovelTranslationSettings(
    @ProtoNumber(1) var promptId: String? = null,
    @ProtoNumber(2) var learnNames: Boolean? = null,
    @ProtoNumber(3) var epoch: String? = null,
    // By chapter url, so a deleted chapter translation stays deleted on the device restored to
    @ProtoNumber(4) var chapterEpochs: Map<String, String> = emptyMap(),
    @ProtoNumber(5) var sourceLanguage: String? = null,
) {
    fun toSettings() = NovelTranslationSettings(promptId, learnNames, epoch, chapterEpochs, sourceLanguage)
}

fun NovelTranslationSettings.toBackup() =
    BackupNovelTranslationSettings(promptId, learnNames, epoch, chapterEpochs, sourceLanguage)
