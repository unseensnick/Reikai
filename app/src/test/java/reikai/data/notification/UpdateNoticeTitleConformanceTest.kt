package reikai.data.notification

import android.app.Application
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.library.LibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.NotificationReceiver
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.util.system.notify
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.runs
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import reikai.data.novel.update.NovelUpdateNotifier
import reikai.domain.download.FakeNotificationShade
import reikai.domain.entry.GetEntryCustomInfo
import reikai.domain.novel.model.CustomNovelInfo
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelChapter
import reikai.util.testAppScope
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.CustomMangaInfo
import tachiyomi.domain.manga.model.Manga
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Instant

/** Both library updaters name an entry by its Edit info title, over each updater's real notifier. */
class UpdateNoticeTitleConformanceTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `the progress notice names the entry by its Edit info title`(
        @Suppress("UNUSED_PARAMETER") name: String,
        half: () -> UpdateNoticeHalf,
    ) = half().use {
        runTest {
            it.showProgress()

            it.progressText() shouldBe "Mine"
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `hide notification content keeps the progress notice from naming the entry`(
        @Suppress("UNUSED_PARAMETER") name: String,
        half: () -> UpdateNoticeHalf,
    ) = half().use {
        runTest {
            it.hideContent()

            it.showProgress()

            it.progressText() shouldBe null
        }
    }

    /** Several sources run at once, so a notice naming one entry would hide the rest. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `the progress notice names every entry being updated`(
        @Suppress("UNUSED_PARAMETER") name: String,
        half: () -> UpdateNoticeHalf,
    ) = half().use {
        runTest {
            it.showProgressOfTwo()

            it.progressText() shouldBe "Mine\nOther"
        }
    }

    /** The manga workers hand over the list their coroutines go on filling, and the adult check can wait. */
    @Test
    fun `an adult title that starts updating during the adult check is not named`() {
        val updating = CopyOnWriteArrayList(listOf(MangaUpdateNoticeHalf.manga))
        val adult = MangaUpdateNoticeHalf.manga.copy(id = 2L, title = "Adult")
        val half = MangaUpdateNoticeHalf { entries ->
            val adultIds = entries.map { it.id }.filterTo(mutableSetOf()) { it == adult.id }
            updating += adult
            adultIds
        }
        half.use {
            runTest {
                it.showProgress(updating)

                it.progressText() shouldBe "Mine"
            }
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("halves")
    fun `the new-chapters summary names a sole updated entry by its Edit info title`(
        @Suppress("UNUSED_PARAMETER") name: String,
        half: () -> UpdateNoticeHalf,
    ) = half().use {
        runTest {
            it.showNewChapters()

            it.summaryText() shouldBe "Mine"
        }
    }

    companion object {
        // Factories, since a half's mocks are global and the last one built would answer for both.
        @JvmStatic
        fun halves() = listOf(
            Arguments.of("manga", { MangaUpdateNoticeHalf() }),
            Arguments.of("novel", { NovelUpdateNoticeHalf() }),
        )
    }
}

/** One updater's notifier over a fake shade, with its single entry renamed "Mine" in Edit info. */
abstract class UpdateNoticeHalf : AutoCloseable {

    protected val shade = FakeNotificationShade()
    protected val context = mockk<Application>(relaxed = true)
    protected val security = SecurityPreferences(InMemoryPreferenceStore())
    private var bigText: CharSequence? = null

    init {
        mockkConstructor(NotificationCompat.BigTextStyle::class)
        every { anyConstructed<NotificationCompat.BigTextStyle>().bigText(any()) } answers {
            bigText = firstArg()
            self as NotificationCompat.BigTextStyle
        }
        // The manga updater posts its per-entry notices from the main thread, which runTest then drives.
        Dispatchers.setMain(StandardTestDispatcher())
        mockkStatic(MAIN_INTENT, NEW_CHAPTERS)
        every { mainActivityPendingIntent(any(), any(), any(), any()) } returns mockk()
        coEvery { any<Context>().notificationCover(any()) } returns null
        every { any<Context>().pluralStringResource(any(), any(), *anyVararg()) } returns "text"
        every { any<Context>().notify(any<List<NotificationManagerCompat.NotificationWithIdAndTag>>()) } just runs
        with(NotificationReceiver.Companion) {
            every { cancelLibraryUpdatePendingBroadcast(any()) } returns mockk()
            every { openChapterPendingActivity(any(), any(), any<Chapter>()) } returns mockk()
            every { openChapterPendingActivity(any(), any(), any<Int>()) } returns mockk()
            every { markAsReadPendingBroadcast(any(), any(), any(), any()) } returns mockk()
            every { downloadChaptersPendingBroadcast(any(), any(), any(), any()) } returns mockk()
            every { cancelNovelLibraryUpdatePendingBroadcast(any()) } returns mockk()
            every { openNovelChapterPendingActivity(any(), any(), any()) } returns mockk()
            every { markNovelAsReadPendingBroadcast(any(), any(), any(), any()) } returns mockk()
            every { downloadNovelChaptersPendingBroadcast(any(), any(), any(), any()) } returns mockk()
        }
    }

    abstract suspend fun showProgress()

    abstract suspend fun showProgressOfTwo()

    abstract suspend fun showNewChapters()

    fun progressText(): CharSequence? = bigText

    fun hideContent() = security.hideNotificationContent.set(true)

    abstract fun summaryText(): CharSequence?

    override fun close() {
        unmockkConstructor(NotificationCompat.BigTextStyle::class)
        shade.close()
        unmockkStatic(MAIN_INTENT, NEW_CHAPTERS)
        Dispatchers.resetMain()
    }

    private companion object {
        const val MAIN_INTENT = "reikai.data.notification.MainActivityPendingIntentKt"
        const val NEW_CHAPTERS = "reikai.data.notification.NewChaptersSummaryKt"
    }
}

class MangaUpdateNoticeHalf(adultIds: (List<Manga>) -> Set<Long> = { emptySet() }) : UpdateNoticeHalf() {

    private val notifier = LibraryUpdateNotifier(
        context = context,
        securityPreferences = security,
        sourceManager = mockk(),
        adultCheckerProvider = { mockk { coEvery { adultIdsAmong(any()) } answers { adultIds(firstArg()) } } },
        getEntryCustomInfo = GetEntryCustomInfo(
            mockk { every { subscribeAll() } returns flowOf(listOf(CUSTOM)) },
            mockk { every { subscribeAll() } returns flowOf(emptyList()) },
        ),
    )

    override suspend fun showProgress() = showProgress(listOf(manga))

    suspend fun showProgress(updating: List<Manga>) = notifier.showProgressNotification(updating, 0, 1)

    override suspend fun showProgressOfTwo() =
        notifier.showProgressNotification(listOf(manga, manga.copy(id = 2L, title = "Other")), 0, 2)

    override suspend fun showNewChapters() =
        notifier.showUpdateNotifications(listOf(manga to arrayOf(Chapter.create().copy(id = 1L, mangaId = 1L))))

    override fun summaryText() = shade.textOf(Notifications.ID_NEW_CHAPTERS)

    companion object {
        val manga = Manga.create().copy(id = 1L, title = "Source title")
        private val CUSTOM = CustomMangaInfo(mangaId = 1L, title = "Mine")
    }
}

class NovelUpdateNoticeHalf : UpdateNoticeHalf() {

    val novel = Novel.create().copy(id = 1L, source = "src", title = "Source title")

    private val notifier = NovelUpdateNotifier(
        context = context,
        securityPreferences = security,
        adultChecker = mockk { coEvery { adultNovelIdsAmong(any()) } returns emptySet() },
        getEntryCustomInfo = GetEntryCustomInfo(
            mockk { every { subscribeAll() } returns flowOf(emptyList()) },
            mockk { every { subscribeAll() } returns flowOf(listOf(CUSTOM)) },
        ),
    )

    override suspend fun showProgress() = notifier.showProgress(listOf(novel), 0, 1)

    override suspend fun showProgressOfTwo() =
        notifier.showProgress(listOf(novel, novel.copy(id = 2L, title = "Other")), 0, 2)

    override suspend fun showNewChapters() = notifier.showResults(listOf(novel to listOf(chapter)))

    override fun summaryText() = shade.textOf(Notifications.ID_NOVEL_LIBRARY_RESULT)

    private companion object {
        val CUSTOM = CustomNovelInfo(novelId = 1L, title = "Mine")
        val chapter = NovelChapter(
            id = 10L,
            novelId = 1L,
            url = "u10",
            name = "Ch 10",
            read = false,
            bookmark = false,
            lastTextProgress = 0L,
            chapterNumber = 10.0,
            sourceOrder = 10L,
            dateFetch = Instant.fromEpochMilliseconds(0L),
            dateUpload = null,
            page = "",
        )
    }
}
