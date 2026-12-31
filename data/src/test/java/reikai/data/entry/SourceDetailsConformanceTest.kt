package reikai.data.entry

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import reikai.data.novel.NovelRepositoryImpl
import reikai.data.novel.mapLibraryNovel
import reikai.domain.entry.ChapterDetails
import reikai.domain.entry.SourceDetails
import reikai.domain.novel.model.Novel
import reikai.domain.novel.model.NovelUpdate
import tachiyomi.data.Database
import tachiyomi.data.DatabaseBindings
import tachiyomi.data.manga.MangaMapper
import tachiyomi.data.manga.MangaRepositoryImpl
import tachiyomi.domain.chapter.model.ChapterStats
import tachiyomi.domain.chapter.model.ChapterThumbnail
import tachiyomi.domain.chapter.model.ContentAccess
import tachiyomi.domain.manga.model.ContentRating
import tachiyomi.domain.manga.model.ExternalLink
import tachiyomi.domain.manga.model.ExtraInfo
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaRating
import tachiyomi.domain.manga.model.MangaRemoteUpdate
import tachiyomi.domain.manga.model.MangaStats
import tachiyomi.domain.manga.model.MangaTracker
import tachiyomi.domain.manga.model.PreferredReadingMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import kotlin.time.Instant

/** What an extension on API 1.7 tells of a series is stored and read back alike for a manga and a novel. */
class SourceDetailsConformanceTest {

    private lateinit var driver: JdbcSqliteDriver
    private lateinit var database: Database

    @BeforeEach
    fun setUp() = runTest {
        driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        Database.Schema.create(driver).await()
        database = DatabaseBindings.providesDatabase(driver)
    }

    @AfterEach
    fun tearDown() = driver.close()

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `a refresh stores every detail, and the library reads them back`(type: Type) = runTest {
        val id = type.add(database, SourceDetails.NONE, favorite = true)

        type.refresh(database, id, FULL)

        (type.read(database, id) to type.inLibrary(database)) shouldBe (FULL to listOf(FULL))
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `an entry found while browsing keeps the details it came with`(type: Type) = runTest {
        val id = type.add(database, FULL, favorite = false)

        type.read(database, id) shouldBe FULL
    }

    @ParameterizedTest
    @EnumSource(Type::class)
    fun `browsing past a library entry leaves its details alone`(type: Type) = runTest {
        val id = type.add(database, SourceDetails.NONE, favorite = true)
        type.refresh(database, id, FULL)

        val _ = type.add(database, SourceDetails(altTitles = listOf("Another")), favorite = false)

        type.read(database, id) shouldBe FULL
    }

    @Test
    fun `a detail the source leaves out keeps the stored one`() {
        SourceDetails(language = "fr").over(FULL) shouldBe FULL.copy(language = "fr")
        SourceDetails.NONE.over(FULL) shouldBe FULL
    }

    /** A screen saves its novel through Java's own serialization, which the value types do not take. */
    @Test
    fun `details survive being saved with a screen`() {
        val bytes = ByteArrayOutputStream().also {
            ObjectOutputStream(it).writeObject(Novel.create().copy(details = FULL))
        }

        val restored = ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).readObject() as Novel

        restored.details shouldBe FULL
    }

    @Test
    fun `a chapter's details survive being saved with a screen`() {
        val details = ChapterDetails(
            ContentAccess.Scheduled(NOW),
            "Side story",
            ChapterThumbnail.of("/t.jpg", 1.5),
            ChapterStats(3, 4),
            hasMusic = true,
        )
        val bytes = ByteArrayOutputStream().also { ObjectOutputStream(it).writeObject(details) }

        ObjectInputStream(ByteArrayInputStream(bytes.toByteArray())).readObject() shouldBe details
    }

    enum class Type {
        MANGA {
            override suspend fun add(database: Database, details: SourceDetails, favorite: Boolean) =
                MangaRepositoryImpl(database).insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = 1L,
                            url = "/a",
                            title = "A",
                            initialized = true,
                            details = details,
                            favoriteAt = NOW.takeIf { favorite },
                        ),
                    ),
                ).single().id

            override suspend fun refresh(database: Database, id: Long, details: SourceDetails) {
                val _ = MangaRepositoryImpl(database).updateRemote(
                    MangaRemoteUpdate(
                        id = id,
                        title = null,
                        author = null,
                        artist = null,
                        description = null,
                        genre = null,
                        status = 0L,
                        thumbnailUrl = null,
                        updateStrategy = UpdateStrategy.ALWAYS_UPDATE,
                        memo = JsonObject(emptyMap()),
                        initialized = true,
                        coverLastModified = null,
                        details = details,
                    ),
                )
            }

            override suspend fun read(database: Database, id: Long) = MangaRepositoryImpl(
                database,
            ).getMangaById(id).details

            override suspend fun inLibrary(database: Database) =
                database.libraryViewQueries.library(MangaMapper::mapLibraryManga).awaitAsList().map { it.manga.details }
        },
        NOVELS {
            override suspend fun add(database: Database, details: SourceDetails, favorite: Boolean) =
                NovelRepositoryImpl(database).insertOrGet(
                    Novel.create().copy(
                        source = "s",
                        url = "/a",
                        title = "A",
                        details = details,
                        favoriteAt = NOW.takeIf { favorite },
                    ),
                )!!.id

            override suspend fun refresh(database: Database, id: Long, details: SourceDetails) {
                val _ = NovelRepositoryImpl(database).update(NovelUpdate(id) { this.details = details })
            }

            override suspend fun read(database: Database, id: Long) = NovelRepositoryImpl(
                database,
            ).getById(id)!!.details

            override suspend fun inLibrary(database: Database) =
                database.novelLibraryViewQueries.novelLibrary(::mapLibraryNovel).awaitAsList().map { it.novel.details }
        }, ;

        abstract suspend fun add(database: Database, details: SourceDetails, favorite: Boolean): Long
        abstract suspend fun refresh(database: Database, id: Long, details: SourceDetails)
        abstract suspend fun read(database: Database, id: Long): SourceDetails
        abstract suspend fun inLibrary(database: Database): List<SourceDetails>
    }

    private companion object {
        val NOW = Instant.fromEpochMilliseconds(1_700_000_000_000L)

        val FULL = SourceDetails(
            altTitles = listOf("Other, title", "Third"),
            banner = "https://example.com/b.jpg",
            language = "en",
            originalLanguage = "ja",
            contentRating = ContentRating.Teen,
            rating = MangaRating(87, 1200),
            preferredReadingMode = PreferredReadingMode.LongStrip,
            externalLinks = listOf(ExternalLink("Shop", "https://example.com", "en")),
            extraInfo = listOf(ExtraInfo("Final chapter", "12")),
            trackers = mapOf(MangaTracker.AniList to "30002"),
            stats = MangaStats(views = 5, followers = 9),
        )
    }
}
