package reikai.domain.translate

import kotlinx.coroutines.flow.MutableSharedFlow
import reikai.data.backup.TranslationBackup
import reikai.domain.library.StoredType

/** Each entry's glossary in memory, through the carry kernel production restores with. */
class FakeGlossaryRepository : GlossaryRepository {
    val stored = mutableMapOf<Pair<StoredType, Long>, List<GlossaryTerm>>()

    override val userTermsChanged = MutableSharedFlow<Pair<StoredType, Long>>(extraBufferCapacity = 64)

    override suspend fun terms(type: StoredType, entryId: Long) = stored[type to entryId].orEmpty()

    override suspend fun put(type: StoredType, entryId: Long, term: GlossaryTerm) {
        stored[type to entryId] = terms(type, entryId).filter { it.source != term.source } + term
        userTermsChanged.tryEmit(type to entryId)
    }

    override suspend fun learn(type: StoredType, entryId: Long, names: List<GlossaryTerm>) =
        names.filter { name -> terms(type, entryId).none { it.source == name.source } }
            .forEach { name -> stored[type to entryId] = terms(type, entryId) + name.copy(learned = true) }

    override suspend fun delete(type: StoredType, entryId: Long, source: String) {
        stored[type to entryId] = terms(type, entryId).filter { it.source != source }
        userTermsChanged.tryEmit(type to entryId)
    }

    override suspend fun termsOf(type: StoredType, entryIds: Collection<Long>) =
        entryIds.associateWith { terms(type, it) }.filterValues { it.isNotEmpty() }

    override suspend fun carry(type: StoredType, entryId: Long, terms: List<GlossaryTerm>) =
        carryGlossary(terms, terms(type, entryId)).forEach { put(type, entryId, it) }
}

class FakeNovelTranslationSettings : NovelTranslationSettingsRepository {
    val stored = mutableMapOf<Long, NovelTranslationSettings>()

    override suspend fun renewEpoch(novelId: Long): String {
        val epoch = "epoch-${stored.size}"
        stored[novelId] = (stored[novelId] ?: NovelTranslationSettings()).copy(epoch = epoch)
        return epoch
    }

    private var renewals = 0

    override suspend fun renewChapterEpochs(novelId: Long, urls: Collection<String>) {
        val held = stored[novelId] ?: NovelTranslationSettings()
        stored[novelId] = held.copy(chapterEpochs = held.chapterEpochs + urls.associateWith { "chapter-${renewals++}" })
    }

    override suspend fun setPrompt(novelId: Long, promptId: String?) {
        stored[novelId] = (stored[novelId] ?: NovelTranslationSettings()).copy(promptId = promptId)
    }

    override suspend fun setLearnNames(novelId: Long, learn: Boolean?) {
        stored[novelId] = (stored[novelId] ?: NovelTranslationSettings()).copy(learnNames = learn)
    }

    override suspend fun setSourceLanguage(novelId: Long, language: String?) {
        stored[novelId] = (stored[novelId] ?: NovelTranslationSettings()).copy(sourceLanguage = language)
    }

    override suspend fun settingsOf(novelIds: Collection<Long>) = stored.filterKeys { it in novelIds }

    override suspend fun restore(novelId: Long, settings: NovelTranslationSettings) {
        val held = stored[novelId] ?: NovelTranslationSettings()
        stored[novelId] = NovelTranslationSettings(
            held.promptId ?: settings.promptId,
            held.learnNames ?: settings.learnNames,
            held.epoch ?: settings.epoch,
            settings.chapterEpochs + held.chapterEpochs,
        )
    }
}

/** A backup step writing and restoring nothing a test does not seed. */
fun noTranslationBackup() = TranslationBackup(FakeGlossaryRepository(), FakeNovelTranslationSettings())
