package mihon.app.di

import android.content.Context
import android.os.SystemClock
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.track.TrackerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import mihon.core.metro.AppCoroutineScope
import reikai.domain.chapter.LocalVolumeRepository
import reikai.domain.download.SourceContacts
import reikai.domain.library.ReikaiLibraryPreferences
import reikai.domain.local.LocalVolumeOwnerRepository
import reikai.domain.manga.MangaChapterSettings
import reikai.domain.manga.MangaGroupCategories
import reikai.domain.manga.MangaMergeManager
import reikai.domain.manga.MangaViewerFlagSettings
import reikai.domain.manga.PropagateTrackerLinks
import reikai.domain.merge.GroupKeptSettings
import reikai.domain.merge.MergeGroupRepository
import reikai.domain.novel.NovelChapterSettings
import reikai.domain.novel.NovelGroupCategories
import reikai.domain.novel.NovelMergeManager
import reikai.domain.novel.NovelViewerFlagSettings
import reikai.domain.novel.track.PropagateNovelTrackerLinks
import reikai.domain.recommendation.ReikaiRecommendationPreferences
import reikai.domain.recommendation.taste.AnilistLibraryFetcher
import reikai.domain.recommendation.taste.BangumiLibraryFetcher
import reikai.domain.recommendation.taste.KitsuLibraryFetcher
import reikai.domain.recommendation.taste.MyAnimeListLibraryFetcher
import reikai.domain.recommendation.taste.ShikimoriLibraryFetcher
import reikai.domain.recommendation.taste.TrackerLibraryFetcher
import reikai.domain.translate.TranslationPreferences
import reikai.novel.local.LocalNovelSource
import reikai.novel.source.NovelSource
import reikai.translate.ChapterTranslationService
import reikai.translate.LanguageDetector
import reikai.translate.NovelQueueSubject
import reikai.translate.QueueSubject
import reikai.translate.Replan
import reikai.translate.SeriesTapStore
import reikai.translate.SeriesTaps
import reikai.translate.TranslationJob
import reikai.translate.TranslationPlanning
import reikai.translate.TranslationQueue
import reikai.translate.TranslationQueueStore
import reikai.translate.TranslationStorage
import reikai.translate.TranslationTaps
import reikai.translate.engine.TranslationEngines
import reikai.translate.mlkit.GeminiNano
import reikai.translate.mlkit.MlKitTranslator
import reikai.translate.page.MangaQueueSubject
import reikai.util.collectEach

/**
 * The Reikai-owned bindings that cannot be a plain annotation on the class.
 */
@BindingContainer
object ReikaiBindings {

    /** One for the app, since the update jobs and both downloaders must read the same contacts. */
    @Provides
    @SingleIn(AppScope::class)
    fun providesSourceContacts(): SourceContacts = SourceContacts(SystemClock::elapsedRealtime)

    /** Google's on-device translation, or the FOSS stand-in that offers none. */
    @Provides
    @SingleIn(AppScope::class)
    fun providesMlKitTranslator(@AppCoroutineScope scope: CoroutineScope): MlKitTranslator = MlKitTranslator(scope)

    /** Gemini Nano on the device, or the FOSS stand-in that has none. */
    @Provides
    @SingleIn(AppScope::class)
    fun providesGeminiNano(): GeminiNano = GeminiNano()

    /** A chapter's language read from its text, where the build can. */
    @Provides
    fun providesLanguageDetector(mlKit: MlKitTranslator): LanguageDetector = LanguageDetector(mlKit::identify)

    /** Each content type as the translation queue and actions reach it. */
    @Provides
    @SingleIn(AppScope::class)
    fun providesQueueSubjects(novels: NovelQueueSubject, manga: MangaQueueSubject): List<QueueSubject> =
        listOf(novels, manga)

    /** The one record of the taps made to translate and what ended them. */
    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationTaps(saved: SeriesTapStore): TranslationTaps = TranslationTaps(SeriesTaps(saved))

    /** Translation's background queue, its pause kept in a preference and its job a WorkManager run. */
    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationQueue(
        subjects: List<QueueSubject>,
        store: TranslationQueueStore,
        preferences: TranslationPreferences,
        translation: ChapterTranslationService,
        engines: TranslationEngines,
        planning: TranslationPlanning,
        taps: TranslationTaps,
        context: Context,
        @AppCoroutineScope scope: CoroutineScope,
    ): TranslationQueue {
        val paused = MutableStateFlow(preferences.queuePaused().get())
        scope.launch { paused.drop(1).collect { preferences.queuePaused().set(it) } }
        val ranAway = MutableStateFlow(preferences.queueRanAway().get())
        scope.launch { ranAway.drop(1).collect { preferences.queueRanAway().set(it) } }
        val queue = TranslationQueue(
            subjects,
            store,
            paused,
            ranAway,
            scope,
            engines,
            payees = { roles -> planning.global().payees(roles) },
            isOn = { preferences.enabled().get() },
            settingsVersion = translation::settingsVersion,
            parallel = { preferences.parallelChapters().get() },
            wholeRun = translation::wholeRun,
            taps,
            translation::forgetSpent,
        ) { TranslationJob.start(context) }
        // What a held chapter waits on: a changed setting, any change of where a language model or the page models
        // stand (a failed download too), or an engine starting or stopping to charge with no setting changed; a chapter
        // finishing changes no other chapter's plan
        scope.launch {
            translation.replans.filter { it !is Replan.Finished }.collectEach("a replan") { queue.wake(it) }
        }
        scope.launch { translation.whole.collectEach("a finished chapter") { queue.finished(it) } }
        return queue
    }

    /** The novel sources the app carries itself, there before any plugin or app loads. */
    @Provides
    fun providesBuiltInNovelSources(local: LocalNovelSource): List<NovelSource> = listOf(local)

    /** Which series lists which local volume, for the series locks, which cannot see the volumes table. */
    @Provides
    fun providesVolumeOwners(volumes: LocalVolumeRepository): LocalVolumeOwnerRepository = volumes

    @Provides
    @SingleIn(AppScope::class)
    fun providesMangaMergeManager(
        repository: MergeGroupRepository,
        preferences: ReikaiLibraryPreferences,
        propagate: PropagateTrackerLinks,
        chapterSettings: MangaChapterSettings,
        viewerFlagSettings: MangaViewerFlagSettings,
        groupCategories: MangaGroupCategories,
    ): MangaMergeManager = MangaMergeManager(
        repository,
        preferences,
        onMerged = GroupKeptSettings(chapterSettings, viewerFlagSettings, groupCategories)::adoptOwner,
    ) { propagate.distribute(it) }

    // The novel propagator arrives deferred because it reads tracks through GetNovelTracks, which
    // takes this manager, and Metro rejects the cycle. The lambda only ever runs inside a suspend
    // function, never during construction, so deferring it is safe.
    @Provides
    @SingleIn(AppScope::class)
    fun providesNovelMergeManager(
        repository: MergeGroupRepository,
        preferences: ReikaiLibraryPreferences,
        propagate: () -> PropagateNovelTrackerLinks,
        chapterSettings: NovelChapterSettings,
        viewerFlagSettings: NovelViewerFlagSettings,
        groupCategories: NovelGroupCategories,
    ): NovelMergeManager = NovelMergeManager(
        repository,
        preferences,
        onMerged = GroupKeptSettings(chapterSettings, viewerFlagSettings, groupCategories)::adoptOwner,
    ) { propagate().distribute(it) }

    @Provides
    fun providesTrackerLibraryFetchers(
        trackerManager: TrackerManager,
        preferences: ReikaiRecommendationPreferences,
    ): List<TrackerLibraryFetcher> = listOf(
        AnilistLibraryFetcher(trackerManager.aniList, preferences),
        MyAnimeListLibraryFetcher(trackerManager.myAnimeList, preferences),
        KitsuLibraryFetcher(trackerManager.kitsu, preferences),
        ShikimoriLibraryFetcher(trackerManager.shikimori, preferences),
        BangumiLibraryFetcher(trackerManager.bangumi, preferences),
    )
}
