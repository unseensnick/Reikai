// A series' translation glossary at 710 and its own translation settings at 711, on BackupManga and BackupNovel
// alike. API keys are not here: they are private settings, carried with Private settings.
package eu.kanade.tachiyomi.data.backup.models

import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoNumber
import reikai.domain.translate.EntryTranslationSettings
import reikai.domain.translate.GlossaryTerm

@Serializable
class BackupGlossaryTerm(
    @ProtoNumber(1) var source: String,
    @ProtoNumber(2) var target: String,
    @ProtoNumber(3) var kind: String = "",
    @ProtoNumber(4) var learned: Boolean = false,
    @ProtoNumber(5) var locked: Boolean = false,
    @ProtoNumber(6) var uses: Int? = null,
    // The language a learned name was learned for; blank for the user's own, and in a backup from before it was kept
    @ProtoNumber(7) var language: String = "",
) {
    fun toTerm() = GlossaryTerm(source, target, kind, learned, locked, uses, language)
}

fun GlossaryTerm.toBackup() = BackupGlossaryTerm(source, target, kind, learned, locked, uses, language)

/** A series' translation glossary (710) and own settings (711), on BackupManga and BackupNovel alike. */
interface BackupTranslationFields {
    var glossary: List<BackupGlossaryTerm>
    var translationSettings: BackupTranslationSettings?
}

@Serializable
class BackupTranslationSettings(
    @ProtoNumber(1) var promptId: String? = null,
    @ProtoNumber(2) var learnNames: Boolean? = null,
    @ProtoNumber(3) var epoch: String? = null,
    // By chapter url, so a deleted chapter translation stays deleted on the device restored to
    @ProtoNumber(4) var chapterEpochs: Map<String, String> = emptyMap(),
    @ProtoNumber(5) var sourceLanguage: String? = null,
    @ProtoNumber(6) var fixEnglish: Boolean? = null,
    // By scanlation group name, then by chapter url
    @ProtoNumber(7) var groupFix: Map<String, Boolean> = emptyMap(),
    @ProtoNumber(8) var chapterFix: Map<String, Boolean> = emptyMap(),
    @ProtoNumber(9) var improvePromptId: String? = null,
    // The epochs here were newer than the storage folder's, so a restore keeps them over the folder's
    @ProtoNumber(10) var folderBehind: Boolean = false,
    // The kinds of manga page text lettered, as the database stores them
    @ProtoNumber(11) var pageKinds: String? = null,
    // The series address each chapter's answers were keyed under, by chapter url, where a local move carried it
    @ProtoNumber(12) var chapterKeyedAs: Map<String, String> = emptyMap(),
    // And the epoch those answers were keyed under there
    @ProtoNumber(13) var chapterKeyedEpochs: Map<String, String> = emptyMap(),
) {
    fun toSettings() = EntryTranslationSettings(
        promptId,
        learnNames,
        epoch,
        chapterEpochs,
        sourceLanguage,
        fixEnglish,
        groupFix,
        chapterFix,
        improvePromptId,
        pageKinds,
        chapterKeyedAs,
        chapterKeyedEpochs,
    )
}

fun EntryTranslationSettings.toBackup(folderBehind: Boolean) = BackupTranslationSettings(
    promptId,
    learnNames,
    epoch,
    chapterEpochs,
    sourceLanguage,
    fixEnglish,
    groupFix,
    chapterFix,
    improvePromptId,
    folderBehind,
    pageKinds,
    chapterKeyedAs,
    chapterKeyedEpochs,
)
