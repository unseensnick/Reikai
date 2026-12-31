package tachiyomi.data

import android.app.ActivityManager
import android.content.Context
import androidx.core.content.getSystemService
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConcurrencyModel.MultipleReadersSingleWriter
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConfiguration
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConnectionFactory
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDatabaseType
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDriver
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.ContributesTo
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import mihon.data.database.DatabaseRepositoryImpl
import reikai.data.LineListColumnAdapter
import reikai.data.recovery.DatabaseRecovery
import reikai.data.recovery.needsSnapshot
import java.io.File

@ContributesTo(AppScope::class)
@BindingContainer
object DatabaseBindings {

    /**
     * WAL on every device, so a write never blocks reads. Low-RAM devices get one reader instead of four, since each
     * connection keeps its own page cache.
     */
    @Provides
    @SingleIn(AppScope::class)
    fun providesSqlDriver(context: Context, databaseRepository: DatabaseRepositoryImpl): SqlDriver {
        val isLowRam = context.getSystemService<ActivityManager>()?.isLowRamDevice == true
        return AndroidxSqliteDriver(
            // RK -->
            connectionFactory = connections,
            databaseType = AndroidxSqliteDatabaseType.FileProvider {
                DatabaseRecovery.get(context).databaseFile().absolutePath
            },
            // RK <--
            schema = Database.Schema,
            // RK: one function, so ForeignKeyEnforcementTest pins the configuration production opens with
            configuration = sqlDriverConfiguration(isLowRam),
            // Runs before the driver compares the schema version, and onOpen once the schema is ready
            onConfigure = {
                val version = executePragmaQuery("user_version", { QueryResult.Value(it.apply { next() }.getLong(0)) })
                // RK: upgrade work runs on a separate, verified connection before the graph starts.
                check(
                    version != null && version <= Database.Schema.version &&
                        !needsSnapshot(version, Database.Schema.version),
                )
                databaseRepository.isMigrating.value = version in 1..<Database.Schema.version
            },
            onOpen = {
                databaseRepository.isMigrating.value = false
            },
        )
    }

    // RK -->
    private val connections = object : AndroidxSqliteConnectionFactory {
        override val driver: SQLiteDriver = BundledSQLiteDriver()

        override fun createConnection(name: String): SQLiteConnection = driver.open(name).apply {
            execSQL("PRAGMA busy_timeout = 3000")
        }
    }

    internal fun upgradeDriver(file: File, schema: SqlSchema<QueryResult.AsyncValue<Unit>>) =
        AndroidxSqliteDriver(
            connectionFactory = connections,
            databaseType = AndroidxSqliteDatabaseType.FileProvider { file.absolutePath },
            schema = schema,
            configuration = sqlDriverConfiguration(isLowRam = true),
        )

    internal fun sqlDriverConfiguration(isLowRam: Boolean) = AndroidxSqliteConfiguration(
        isForeignKeyConstraintsEnabled = true,
        concurrencyModel = MultipleReadersSingleWriter(isWal = true, walCount = if (isLowRam) 1 else 4),
    )
    // RK <--

    @Provides
    @SingleIn(AppScope::class)
    fun providesDatabase(driver: SqlDriver): Database {
        return Database(
            driver = driver,
            historyAdapter = History.Adapter(
                read_atAdapter = InstantColumnAdapter,
            ),
            mangaAdapter = Manga.Adapter(
                remote_genreAdapter = StringListColumnAdapter,
                remote_update_strategyAdapter = UpdateStrategyColumnAdapter,
                remote_memoAdapter = MemoColumnAdapter,
                user_favorite_atAdapter = InstantColumnAdapter,
                state_chapter_last_updateAdapter = InstantColumnAdapter,
                state_chapter_next_updateAdapter = LocalDateColumnAdapter,
                state_cover_last_modifiedAdapter = InstantColumnAdapter,
                // RK -->
                remote_alt_titlesAdapter = JsonStringListColumnAdapter,
                remote_content_ratingAdapter = ContentRatingColumnAdapter,
                remote_ratingAdapter = MangaRatingColumnAdapter,
                remote_external_linksAdapter = ExternalLinksColumnAdapter,
                remote_extra_infoAdapter = ExtraInfoColumnAdapter,
                remote_trackersAdapter = MangaTrackersColumnAdapter,
                remote_statsAdapter = MangaStatsColumnAdapter,
                // RK <--
            ),
            chapterAdapter = Chapter.Adapter(
                remote_date_uploadAdapter = InstantColumnAdapter,
                remote_memoAdapter = MemoColumnAdapter,
                user_last_page_readAdapter = IntColumnAdapter,
                state_date_fetchAdapter = InstantColumnAdapter,
                page_countAdapter = IntColumnAdapter, // RK: the page count column
                // RK -->
                remote_scanlatorsAdapter = JsonStringListColumnAdapter,
                remote_content_accessAdapter = IntColumnAdapter,
                remote_unlock_atAdapter = InstantColumnAdapter,
                remote_thumbnailAdapter = ChapterThumbnailColumnAdapter,
                remote_statsAdapter = ChapterStatsColumnAdapter,
                // RK <--
            ),
            manga_trackAdapter = Manga_track.Adapter(
                start_dateAdapter = InstantColumnAdapter,
                finish_dateAdapter = InstantColumnAdapter,
                started_onAdapter = TrackDateColumnAdapter,
                finished_onAdapter = TrackDateColumnAdapter,
            ),
            // RK --> light-novel vertical
            novelsAdapter = Novels.Adapter(
                genreAdapter = StringListColumnAdapter,
                last_updateAdapter = InstantColumnAdapter,
                update_strategyAdapter = UpdateStrategyColumnAdapter,
                cover_last_modifiedAdapter = InstantColumnAdapter,
                next_updateAdapter = LocalDateColumnAdapter,
                favorite_atAdapter = InstantColumnAdapter,
                remote_alt_titlesAdapter = JsonStringListColumnAdapter,
                remote_content_ratingAdapter = ContentRatingColumnAdapter,
                remote_ratingAdapter = MangaRatingColumnAdapter,
                remote_external_linksAdapter = ExternalLinksColumnAdapter,
                remote_extra_infoAdapter = ExtraInfoColumnAdapter,
                remote_trackersAdapter = MangaTrackersColumnAdapter,
                remote_statsAdapter = MangaStatsColumnAdapter,
            ),
            novel_chaptersAdapter = Novel_chapters.Adapter(
                scanlatorsAdapter = JsonStringListColumnAdapter,
                remote_content_accessAdapter = IntColumnAdapter,
                remote_unlock_atAdapter = InstantColumnAdapter,
                remote_thumbnailAdapter = ChapterThumbnailColumnAdapter,
                remote_statsAdapter = ChapterStatsColumnAdapter,
                date_fetchAdapter = InstantColumnAdapter,
                date_uploadAdapter = InstantColumnAdapter,
            ),
            novel_historyAdapter = Novel_history.Adapter(
                last_readAdapter = InstantColumnAdapter,
            ),
            novel_tracksAdapter = Novel_tracks.Adapter(
                start_dateAdapter = InstantColumnAdapter,
                finish_dateAdapter = InstantColumnAdapter,
                started_onAdapter = TrackDateColumnAdapter,
                finished_onAdapter = TrackDateColumnAdapter,
            ),
            // RK: manga custom-info overlay
            custom_manga_infoAdapter = Custom_manga_info.Adapter(
                genreAdapter = StringListColumnAdapter,
                alt_titlesAdapter = LineListColumnAdapter,
            ),
            // RK: novel custom-info overlay
            custom_novel_infoAdapter = Custom_novel_info.Adapter(
                genreAdapter = StringListColumnAdapter,
                alt_titlesAdapter = LineListColumnAdapter,
            ),
            // RK <--
        )
    }
}
