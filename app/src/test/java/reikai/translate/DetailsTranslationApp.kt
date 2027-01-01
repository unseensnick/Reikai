@file:OptIn(EngineTransport::class)

package reikai.translate

import com.hippo.unifile.UniFile
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import reikai.domain.db.PassThroughTransactions
import reikai.domain.library.StoredType
import reikai.domain.novel.model.Novel
import reikai.domain.translate.FakeEntryTranslationSettings
import reikai.domain.translate.FakeGlossaryRepository
import reikai.domain.translate.MemoryTranslationCache
import reikai.domain.translate.NoPendingCarries
import reikai.domain.translate.TranslationPreferences
import reikai.presentation.details.DetailsPageTranslations
import reikai.presentation.recents.EmittingPreferenceStore
import reikai.translate.engine.EngineSelection
import reikai.translate.engine.EngineTransport
import reikai.translate.engine.Readiness
import reikai.translate.engine.TagHandling
import reikai.translate.engine.TranslationEngine
import reikai.translate.engine.TranslationRequest
import reikai.translate.engine.TranslationResult
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/** An engine that prefixes its name, counting what it is sent; [charges] as one that bills does. */
internal class CountingEngine(override val name: String, var charges: Boolean = true) : TranslationEngine {
    override val id = 9L
    override val requiresApiKey = true
    override val isOffline = false
    override var cacheKey = name
    override val tags = TagHandling.AS_WRITTEN
    override val takesPrompt = true
    override val chargesPerUse get() = charges
    val requests = mutableListOf<List<String>>()

    /** The names listed with each request. */
    val terms = mutableListOf<List<Pair<String, String>>>()

    /** Held here until completed, as a request on its way. */
    var gate: CompletableDeferred<Unit>? = null
    var answer: (String) -> String = { "$name $it" }
    var error: TranslationResult.ErrorCode? = null

    /** Why a request of these texts is refused, null for an answer. */
    var refuses: (List<String>) -> TranslationResult.ErrorCode? = { null }
    var readiness = Readiness.READY

    override suspend fun readiness(from: String, to: String) = readiness

    override suspend fun translate(request: TranslationRequest): TranslationResult {
        // As every network engine does once its request is built
        currentCoroutineContext()[SpendGate]?.check(this)
        requests += request.texts
        terms += request.terms
        gate?.await()
        (error ?: refuses(request.texts))?.let { return TranslationResult.Error("refused", it) }
        return TranslationResult.Success(request.texts.map(answer))
    }
}

/**
 * What translates a details page, over a real folder at [root] and one database: [restarted] gives it as the app starts
 * again, with only those two left. Its one manga and one novel, of id 1, are in Korean.
 */
internal class DetailsTranslationApp(
    private val scope: CoroutineScope,
    private val root: File,
    val engine: CountingEngine = CountingEngine("Example AI"),
    val cache: MemoryTranslationCache = MemoryTranslationCache(),
    val preferences: TranslationPreferences = TranslationPreferences(EmittingPreferenceStore()).apply {
        enabled().set(true)
        translateNovels().set(true)
        targetLanguage().set("en")
    },
) {
    var picked: TranslationEngine? = engine
    val modelsChanged = MutableSharedFlow<Unit>()
    val engines = object : EngineSelection {
        override fun selected() = picked
        override val modelsChanged get() = this@DetailsTranslationApp.modelsChanged
    }

    /** The language its sources name, "all" being one of many. */
    var sourceLanguage = "ko"

    /** What a text's words are told to be, null where that cannot be told. */
    var identifiedAs: (String) -> String? = { null }
    val folder = TranslationFolder(
        mockk(),
        mockk<StorageManager> {
            every { getTranslationsDirectory() } returns UniFile.fromFile(root)
            every { changes } returns MutableSharedFlow()
        },
    )
    val storage = TranslationStorage(cache, folder, NoPendingCarries)
    private val paid = PaidRequests()
    private val echoes = EchoedAnswers { null }
    val glossary = FakeGlossaryRepository()
    private val settings = SeriesTranslationSettings(FakeEntryTranslationSettings(), folder, PassThroughTransactions)
    val spellings = FakeSpellings(glossary)
    val planning = TranslationPlanning(preferences, engines, glossary, mockk(relaxed = true), spellings)
    private val identifier = LanguageDetector { identifiedAs(it) }
    private val languages = SeriesLanguage(
        preferences,
        settings,
        mockk { coEvery { getMangaByIds(any()) } returns listOf(Manga.create().copy(id = 1, source = 7)) },
        mockk { coEvery { getById(any()) } returns Novel.create().copy(id = 1, source = "src", url = "/s") },
        mockk { coEvery { get(any<Long>()) } returns mockk { every { lang } answers { sourceLanguage } } },
        mockk { coEvery { langOf(any()) } answers { sourceLanguage } },
        mockk(),
        identifier,
    )
    private val chapterTranslator = ChapterTranslator(scope, storage, spellings, echoes, paid)
    val chapterNames =
        ChapterNameTranslation(preferences, planning, settings, chapterTranslator, storage, identifier)
    val names = ChapterListNames(scope, chapterNames, storage, echoes, paid, languages, planning)
    private val titles = TitleTranslator(preferences, engines, planning, storage, languages, echoes, paid)
    val texts = DetailsTexts(scope, titles, storage, languages, identifier, planning)
    val pages = DetailsPageTranslations(texts, names, planning, storage, engines, preferences)

    init {
    }

    fun restarted(with: CountingEngine = engine) = DetailsTranslationApp(scope, root, with, cache, preferences)

    companion object {
        fun seriesOf(type: StoredType, id: Long = 1) = when (type) {
            StoredType.MANGA -> TranslatedSeries.manga(id, 7, if (id == 1L) "/s" else "/s$id")
            StoredType.NOVELS -> TranslatedSeries.novel(id, "src", if (id == 1L) "/s" else "/s$id")
        }
    }
}
