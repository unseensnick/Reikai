package eu.kanade.tachiyomi.data.notification

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.NotificationManagerCompat.IMPORTANCE_DEFAULT
import androidx.core.app.NotificationManagerCompat.IMPORTANCE_HIGH
import androidx.core.app.NotificationManagerCompat.IMPORTANCE_LOW
import eu.kanade.tachiyomi.util.system.buildNotificationChannel
import eu.kanade.tachiyomi.util.system.buildNotificationChannelGroup
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/**
 * Class to manage the basic information of all the notifications used in the app.
 */
object Notifications {

    /**
     * Common notification channel and ids used anywhere.
     */
    const val CHANNEL_COMMON = "common_channel"
    const val ID_DOWNLOAD_IMAGE = 2
    const val ID_WORKER_START_FAILURE = 3 // RK: a background job that could not be built
    const val ID_RECOVERY_WAIT = 4 // RK: expedited work waiting for a database decision

    /**
     * Notification channel and ids used by the library updater.
     */
    private const val GROUP_LIBRARY = "group_library"
    const val CHANNEL_LIBRARY_PROGRESS = "library_progress_channel"
    const val ID_LIBRARY_PROGRESS = -101
    const val ID_LIBRARY_SIZE_WARNING = -103
    const val CHANNEL_LIBRARY_ERROR = "library_errors_channel"
    const val ID_LIBRARY_ERROR = -102

    // RK: how many per-entry notifications either library updater may post. Android refuses
    //     everything a package posts past 50 live notifications, so an unbounded update loses its
    //     tail, and the group summary with it if the summary is posted last. Both updaters stop
    //     short of the budget and leave room for downloads, backups and progress.
    const val MAX_ENTRY_UPDATE_NOTIFICATIONS = 20

    // RK: light-novel chapter update job, grouped with the manga library updater
    const val CHANNEL_NOVEL_LIBRARY_PROGRESS = "novel_library_progress_channel"
    const val ID_NOVEL_LIBRARY_PROGRESS = -104
    const val CHANNEL_NOVEL_LIBRARY_RESULT = "novel_library_result_channel"
    const val ID_NOVEL_LIBRARY_RESULT = -105
    const val GROUP_NOVEL_NEW_CHAPTERS = "eu.kanade.tachiyomi.NOVEL_NEW_CHAPTERS"
    const val CHANNEL_NOVEL_LIBRARY_ERROR = "novel_library_errors_channel"
    const val ID_NOVEL_LIBRARY_ERROR = -106

    // RK: E-Hentai favorited-gallery update checker, grouped with the library updater.
    const val CHANNEL_LIBRARY_EHENTAI = "library_ehentai_channel"

    // -110, not -106: that collided with ID_NOVEL_LIBRARY_ERROR, so a gallery update replaced the
    // novel updater's error notification and its cancel() dismissed one the user had not seen.
    const val ID_EHENTAI_PROGRESS = -110
    const val ID_EHENTAI_ERROR = -107

    // RK: the E-Hentai favorites backup's progress, apart from the update checker's so a backup
    // and a gallery check running together never replace or cancel each other's notification.
    const val ID_EHENTAI_BACKUP_PROGRESS = -111

    // RK: library-wide tracker refresh. Its own ids on the shared library channels, so its progress
    // neither overwrites nor is overwritten by a chapter update running beside it.
    const val ID_TRACKER_REFRESH_PROGRESS = -108
    const val ID_TRACKER_REFRESH_RESULT = -109

    // RK: exporting novels as EPUB, on the common channel
    const val ID_EPUB_EXPORT_PROGRESS = -112
    const val ID_EPUB_EXPORT_RESULT = -113

    // RK: exporting translated manga pages as CBZ, on the common channel
    const val ID_PAGES_EXPORT_PROGRESS = -118
    const val ID_PAGES_EXPORT_RESULT = -119
    const val ID_CHAPTER_RECOVERY = -120 // RK: one summary for both content types

    // RK: novel translation's background queue, on the common channel
    const val ID_TRANSLATION_PROGRESS = -114
    const val ID_TRANSLATION_FAILED = -117 // RK: chapters the queue could not translate

    // RK: the manga page models' download and its failure, on the common channel
    const val ID_PAGE_MODELS_PROGRESS = -115
    const val ID_PAGE_MODELS_FAILED = -116

    /**
     * Notification channel and ids used by the downloader.
     */
    private const val GROUP_DOWNLOADER = "group_downloader"
    const val CHANNEL_DOWNLOADER_PROGRESS = "downloader_progress_channel"
    const val ID_DOWNLOAD_CHAPTER_PROGRESS = -201
    const val ID_DOWNLOAD_CHAPTER_PAUSED = -203
    const val CHANNEL_DOWNLOADER_ERROR = "downloader_error_channel"
    const val ID_DOWNLOAD_CHAPTER_ERROR = -202

    // RK: light-novel chapter downloader, grouped with the manga downloader
    const val CHANNEL_NOVEL_DOWNLOADER = "novel_downloader_progress_channel"
    const val ID_NOVEL_DOWNLOADER = -205

    // RK: the novel downloader's paused entry. Not the worker's foreground id, which WorkManager
    // takes down when the paused worker stops, sometimes after this has been posted.
    const val ID_NOVEL_DOWNLOADER_PAUSED = -207

    // RK: novel download failure notification (own id on the shared errors channel, so it neither
    // overwrites nor is overwritten by the ongoing progress entry).
    const val ID_NOVEL_DOWNLOADER_ERROR = -206

    /**
     * Notification channel and ids used by the library updater.
     */
    const val CHANNEL_NEW_CHAPTERS = "new_chapters_channel"
    const val ID_NEW_CHAPTERS = -301
    const val GROUP_NEW_CHAPTERS = "eu.kanade.tachiyomi.NEW_CHAPTERS"

    /**
     * Notification channel and ids used by the backup/restore system.
     */
    private const val GROUP_BACKUP_RESTORE = "group_backup_restore"
    const val CHANNEL_BACKUP_RESTORE_PROGRESS = "backup_restore_progress_channel"
    const val ID_BACKUP_PROGRESS = -501
    const val ID_RESTORE_PROGRESS = -503
    const val CHANNEL_BACKUP_RESTORE_COMPLETE = "backup_restore_complete_channel_v2"
    const val ID_BACKUP_COMPLETE = -502
    const val ID_RESTORE_COMPLETE = -504

    // RK: MangaDex follow/library sync worker progress + completion channel.
    const val CHANNEL_MANGADEX = "mangadex_sync_channel"
    const val ID_MANGADEX_PROGRESS = -601
    const val ID_MANGADEX_COMPLETE = -602

    /**
     * Notification channel used for Incognito Mode
     */
    const val CHANNEL_INCOGNITO_MODE = "incognito_mode_channel"
    const val ID_INCOGNITO_MODE = -701

    // RK: novel read-aloud (TTS) media-style playback notification
    const val CHANNEL_NOVEL_TTS = "novel_tts_channel"
    const val ID_NOVEL_TTS = -801

    /**
     * Notification channel and ids used for extension updates.
     */
    private const val GROUP_APK_UPDATES = "group_apk_updates"
    const val CHANNEL_EXTENSIONS_UPDATE = "ext_apk_update_channel"
    const val ID_UPDATES_TO_EXTS = -401
    const val ID_EXTENSION_INSTALLER = -402

    // RK: light-novel plugin updates, grouped with the APK/extension updates.
    const val CHANNEL_LN_PLUGIN_UPDATE = "ln_plugin_update_channel"
    const val ID_LN_PLUGIN_UPDATES = -403

    private val deprecatedChannels = listOf(
        "downloader_channel",
        "downloader_complete_channel",
        "backup_restore_complete_channel",
        "library_channel",
        "library_progress_channel",
        "updates_ext_channel",
        "downloader_cache_renewal",
        "crash_logs_channel",
        "library_skipped_channel",
        "app_apk_update_channel",
    )

    /**
     * Creates the notification channels introduced in Android Oreo.
     * This won't do anything on Android versions that don't support notification channels.
     *
     * @param context The application context.
     */
    fun createChannels(context: Context) {
        val notificationManager = NotificationManagerCompat.from(context)

        // Delete old notification channels
        deprecatedChannels.forEach(notificationManager::deleteNotificationChannel)

        notificationManager.createNotificationChannelGroupsCompat(
            listOf(
                buildNotificationChannelGroup(GROUP_BACKUP_RESTORE) {
                    setName(context.stringResource(MR.strings.label_backup))
                },
                buildNotificationChannelGroup(GROUP_DOWNLOADER) {
                    setName(context.stringResource(MR.strings.download_notifier_downloader_title))
                },
                buildNotificationChannelGroup(GROUP_LIBRARY) {
                    setName(context.stringResource(MR.strings.label_library))
                },
                buildNotificationChannelGroup(GROUP_APK_UPDATES) {
                    setName(context.stringResource(MR.strings.label_recent_updates))
                },
            ),
        )

        notificationManager.createNotificationChannelsCompat(
            listOf(
                buildNotificationChannel(CHANNEL_COMMON, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_common))
                },
                buildNotificationChannel(CHANNEL_LIBRARY_PROGRESS, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_progress))
                    setGroup(GROUP_LIBRARY)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_LIBRARY_ERROR, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_errors))
                    setGroup(GROUP_LIBRARY)
                    setShowBadge(false)
                },
                // RK --> light-novel chapter update job
                buildNotificationChannel(CHANNEL_NOVEL_LIBRARY_PROGRESS, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_novel_update_progress))
                    setGroup(GROUP_LIBRARY)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_NOVEL_LIBRARY_RESULT, IMPORTANCE_DEFAULT) {
                    setName(context.stringResource(MR.strings.channel_novel_new_chapters))
                    setGroup(GROUP_LIBRARY)
                },
                buildNotificationChannel(CHANNEL_NOVEL_LIBRARY_ERROR, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_novel_update_errors))
                    setGroup(GROUP_LIBRARY)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_LIBRARY_EHENTAI, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_ehentai_updates))
                    setGroup(GROUP_LIBRARY)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_MANGADEX, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_mangadex_sync))
                    setGroup(GROUP_LIBRARY)
                    setShowBadge(false)
                },
                // RK <--
                buildNotificationChannel(CHANNEL_NEW_CHAPTERS, IMPORTANCE_DEFAULT) {
                    setName(context.stringResource(MR.strings.channel_new_chapters))
                },
                buildNotificationChannel(CHANNEL_DOWNLOADER_PROGRESS, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_progress))
                    setGroup(GROUP_DOWNLOADER)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_DOWNLOADER_ERROR, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_errors))
                    setGroup(GROUP_DOWNLOADER)
                    setShowBadge(false)
                },
                // RK --> light-novel chapter downloader
                buildNotificationChannel(CHANNEL_NOVEL_DOWNLOADER, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_novel_downloads))
                    setGroup(GROUP_DOWNLOADER)
                    setShowBadge(false)
                },
                // RK <--
                buildNotificationChannel(CHANNEL_BACKUP_RESTORE_PROGRESS, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.channel_progress))
                    setGroup(GROUP_BACKUP_RESTORE)
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_BACKUP_RESTORE_COMPLETE, IMPORTANCE_HIGH) {
                    setName(context.stringResource(MR.strings.channel_complete))
                    setGroup(GROUP_BACKUP_RESTORE)
                    setShowBadge(false)
                    setSound(null, null)
                },
                buildNotificationChannel(CHANNEL_INCOGNITO_MODE, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.pref_incognito_mode))
                },
                // RK: novel read-aloud (TTS) playback notification
                buildNotificationChannel(CHANNEL_NOVEL_TTS, IMPORTANCE_LOW) {
                    setName(context.stringResource(MR.strings.tts_novel_read_aloud))
                    setShowBadge(false)
                },
                buildNotificationChannel(CHANNEL_EXTENSIONS_UPDATE, IMPORTANCE_DEFAULT) {
                    setGroup(GROUP_APK_UPDATES)
                    setName(context.stringResource(MR.strings.channel_ext_updates))
                },
                // RK -->
                buildNotificationChannel(CHANNEL_LN_PLUGIN_UPDATE, IMPORTANCE_DEFAULT) {
                    setGroup(GROUP_APK_UPDATES)
                    setName(context.stringResource(MR.strings.channel_ln_plugin_updates))
                },
                // RK <--
            ),
        )
    }
}
